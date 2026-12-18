package ru.meerbot.sdk.state

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import ru.meerbot.sdk.resources.*
import ru.meerbot.sdk.network.ApiClient
import ru.meerbot.sdk.network.ChatStreamEvent
import ru.meerbot.sdk.network.SseEvent
import ru.meerbot.sdk.network.MeerBotError
import ru.meerbot.sdk.network.MeerBotConfiguration
import ru.meerbot.sdk.testing.ScriptedDispatcher
import ru.meerbot.sdk.testing.TestMainThread
import ru.meerbot.sdk.ui.halfVisible
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList

/** Дождаться состояния подпиской на StateFlow, а не опросом с паузами. */
private fun awaitState(controller: ChatController, timeoutMs: Long, check: (ChatState) -> Boolean) {
    val reached = runBlocking { withTimeoutOrNull(timeoutMs) { controller.state.first(check) } }
    if (reached == null) fail("состояние не дождалось условия: ${controller.state.value}")
}

/** Все задачи scope доработали: отменённые — дошли до конца, новых запросов быть не может. */
private fun awaitIdle(scope: CoroutineScope) = runBlocking {
    withTimeout(5_000) { scope.coroutineContext.job.children.toList().joinAll() }
}

/** ISO-8601 `createdAt` сервера. Эхо сверяется со временем отправки, поэтому «сейчас» — настоящее. */
private fun iso(ms: Long = System.currentTimeMillis()): String = Instant.ofEpochMilli(ms).toString()

private const val DAY_MS = 24 * 60 * 60 * 1000L

/**
 * Поведение на границе сети: что видит пользователь при обрыве, повторе, приходе истории.
 *
 * Старт канала — это ДВА запроса: рукопожатие `/mobile/register` и догон `/mobile/messages`.
 * История подтягивается всегда, потому что диалог у канала один на устройство и сервер —
 * единственный источник правды о нём.
 */
class ChatControllerTest {

    private lateinit var server: MockWebServer
    private val main = TestMainThread()
    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        scope = CoroutineScope(SupervisorJob() + main.dispatcher)
    }

    @After
    fun tearDown() {
        ChatController.managerPollIntervalMs = 6_000L
        ChatController.idlePollIntervalMs = 12_000L
        scope.cancel()
        main.close()
        server.shutdown()
    }

    private fun apiClient(): ApiClient = ApiClient(
        config = MeerBotConfiguration(
            apiKey = "pk_live_mobile",
            baseUrl = server.url("/").toString().trimEnd('/'),
            sdkVersion = "0.2.0-test",
        ),
        visitorUuid = "11111111-1111-1111-1111-111111111111",
        installationId = "and-22222222-2222-2222-2222-222222222222",
    )

    private fun controller(client: ApiClient = apiClient()): ChatController =
        ChatController(client = client, scope = scope)

    /** Рукопожатие канала: ни приветствия, ни режима оно не отдаёт — только сессию. */
    private fun register() = MockResponse().setBody(
        """{"deviceId":"42","jwt":"jwt-1","expiresIn":900,"attestationRequired":false,"identity":{"status":"not_provided"}}"""
    )

    /** Догон истории. Режим диалога приходит именно отсюда. */
    private fun history(mode: String = "ai", messages: String = "", hasMore: Boolean = false) = MockResponse().setBody(
        """{"messages":[$messages],"hasMore":$hasMore,"mode":"$mode"}"""
    )

    private fun sse(body: String) = MockResponse()
        .setHeader("Content-Type", "text/event-stream")
        .setBody(body)

    private val metaFrame = "event: meta\ndata: {\"conversationId\":3,\"mode\":\"ai\"}\n\n"

    /**
     * Поток, оборванный посреди тела. MockWebServer отдаёт половину тела и рвёт соединение,
     * поэтому после значимых кадров идёт заполнитель: они гарантированно в первой половине.
     */
    private fun brokenStream(frames: String) = sse(
        frames + "data: {\"choices\":[{\"delta\":{\"content\":\"нача\"}}]}\n\n" +
            "event: heartbeat\ndata: {}\n\n".repeat(40),
    ).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)

    /** Стартовать и дождаться готовности: рукопожатие + пустая история. */
    private fun started(
        mode: String = "ai",
        messages: String = "",
        client: ApiClient = apiClient(),
        hasMore: Boolean = false,
    ): ChatController {
        server.enqueue(register())
        server.enqueue(history(mode = mode, messages = messages, hasMore = hasMore))
        val controller = controller(client)
        main.run { controller.start() }
        await(controller) { it.ready }
        return controller
    }

    private fun await(controller: ChatController, timeoutMs: Long = 5_000, check: (ChatState) -> Boolean) =
        awaitState(controller, timeoutMs, check)

    /** Дождаться, пока доработают все задачи контроллера, — вместо паузы наугад. */
    private fun awaitControllerIdle() = awaitIdle(scope)

    @Test
    fun `старт поднимает сессию и подтягивает прошлую переписку`() {
        val controller = started(
            messages = """{"id":7,"role":"assistant","content":"мы на связи","createdAt":"2026-08-14T10:00:00.000Z"}"""
        )

        assertEquals("мы на связи", controller.state.value.messages.single().content)
        assertEquals("/api/v1/mobile/register", server.takeRequest().path)
        assertTrue(server.takeRequest().path!!.startsWith("/api/v1/mobile/messages"))
    }

    @Test
    fun `история сохраняет цитату и реакцию и отвергает недопустимые поля`() {
        val reply = JSONObject(row(8L)).put("replyTo", JSONObject()
            .put("id", 7).put("authorKind", "manager").put("text", "Ответ поддержки")).put("reaction", "❤️")
        val malformed = JSONObject(row(9L)).put("replyTo", JSONObject()
            .put("id", -1).put("authorKind", "manager").put("text", "x")).put("reaction", "???")
        val controller = started(messages = "$reply,$malformed")
        val (first, second) = controller.state.value.messages
        assertEquals(MessageQuote(7L, "manager", "Ответ поддержки"), first.replyTo)
        assertEquals("❤️", first.reaction)
        assertNull(second.replyTo)
        assertNull(second.reaction)
        val store = ChatStore()
        store.replaceAll(listOf(first))
        store.recordReaction(8L, "👍")
        store.mergeServerMessages(listOf(first), emptyMap(), updateReactions = false)
        assertEquals("👍", store.messages.single().reaction)
        store.mergeServerMessages(listOf(first.copy(reaction = null)))
        assertNull(store.messages.single().reaction)
        assertEquals(first.replyTo, store.messages.single().replyTo)
    }

    @Test
    fun `повтор передаёт прежний номер цитаты и ключ без подстановки цитаты в текст`() {
        val controller = started(messages = row(7L, "текст"))
        server.takeRequest()
        server.takeRequest()
        assertEquals(false, main.run { controller.sendReply("ответ", emptyList(), 404L) })
        server.enqueue(ScriptedDispatcher.error(502, "bad_gateway"))
        assertTrue(main.run { controller.sendReply("ответ", emptyList(), 7L) })
        await(controller) { it.retryable != null }
        val failed = controller.state.value.messages.single { it.failed }
        assertEquals(MessageQuote(7L, "ai", "текст"), failed.replyTo)
        val initial = JSONObject(server.takeRequest().body.readUtf8())
        assertEquals(7L, initial.getLong("replyToMessageId"))
        assertEquals("ответ", initial.getString("message"))
        server.enqueue(sse("data: {\"choices\":[{\"delta\":{\"content\":\"готово\"}}]}\n\ndata: [DONE]\n\n"))
        server.enqueue(history())
        main.run { controller.retry() }
        await(controller) { !it.sending && it.messages.any { m -> m.content == "готово" } }
        val retry = JSONObject(server.takeRequest().body.readUtf8())
        assertEquals(7L, retry.getLong("replyToMessageId"))
        assertEquals(initial.getString("clientMessageId"), retry.getString("clientMessageId"))
        assertEquals(failed.replyTo, controller.state.value.messages.single { it.role == "user" }.replyTo)
    }

    @Test
    fun `реакция изменяется только после подтверждения сервера и снимается явным null`() {
        val controller = started(messages = row(7L))
        server.takeRequest()
        server.takeRequest()
        fun put(emoji: String?, response: MockResponse): Throwable? {
            server.enqueue(response)
            val error = main.runSuspending { runCatching { controller.setReaction(7L, emoji) }.exceptionOrNull() }
            val request = server.takeRequest()
            assertEquals("PUT", request.method)
            assertEquals("/api/v1/mobile/messages/7/reaction", request.path)
            assertEquals("Bearer jwt-1", request.getHeader("Authorization"))
            val body = JSONObject(request.body.readUtf8())
            assertTrue(body.has("emoji"))
            if (emoji == null) assertTrue(body.isNull("emoji")) else assertEquals(emoji, body.getString("emoji"))
            return error
        }
        fun confirmation(id: Long, value: String?) = MockResponse().setBody(JSONObject()
            .put("messageId", id).put("reaction", value ?: JSONObject.NULL).toString())
        fun current() = controller.state.value.messages.single().reaction
        assertNull(put("👍", confirmation(7, "👍")))
        assertEquals("👍", current())
        assertTrue(put("😂", confirmation(8, "😂")) is MeerBotError.InvalidResponse)
        assertEquals("👍", current())
        assertTrue(put(null, ScriptedDispatcher.error(404, "message_not_found")) is MeerBotError.Http)
        assertEquals("👍", current())
        assertNull(put("🙏", confirmation(7, "🙏")))
        assertEquals("🙏", current())
        assertNull(put(null, confirmation(7, null)))
        assertNull(current())
    }

    @Test
    fun `ответ обеим сторонам возможен только после доставки`() {
        val mine = ChatMessage(role = "user", serverId = 3, content = "Файл")
        val manager = ChatMessage(role = "assistant", author = "manager", serverId = 5, content = "Получен")
        assertEquals(MessageQuote(3, "user", "Файл"), mine.quote())
        assertEquals(MessageQuote(5, "manager", "Получен"), manager.quote())
        assertNull(mine.copy(serverId = null).quote())
        assertNull(mine.copy(failed = true).quote())
        assertNull(manager.copy(streaming = true).quote())
    }

    @Test
    fun `пустая страница обновляет реакции старых сообщений и обходит всю ленту`() {
        val controller = started(messages = (1L..80L).joinToString(",") { row(it) })
        server.takeRequest()
        server.takeRequest()
        val requested = mutableSetOf<Long>()
        repeat(3) {
            server.enqueue(MockResponse().setBody(
                """{"messages":[],"hasMore":false,"mode":"ai","reactions":[{"messageId":1,"reaction":"🙏","managerReaction":"👍"}]}""",
            ))
            assertNull(main.runSuspending { controller.refreshNow(silent = true) })
            val url = checkNotNull(server.takeRequest().requestUrl)
            assertEquals("80", url.queryParameter("since"))
            val ids = checkNotNull(url.queryParameter("reactionIds")).split(',').map(String::toLong)
            assertTrue(ids.size <= 50)
            assertEquals(ids.size, ids.toSet().size)
            assertTrue(80L in ids)
            requested.addAll(ids)
            if (1L !in requested) assertNull(controller.state.value.messages.first().managerReaction)
        }
        assertEquals((1L..80L).toSet(), requested)
        val first = controller.state.value.messages.first()
        assertEquals("🙏", first.reaction)
        assertEquals("👍", first.managerReaction)
        assertEquals(80, controller.state.value.messages.size)
    }

    @Test
    fun `снимок до PUT обновляет только реакцию менеджера и не откатывает выбор клиента`() {
        val dispatcher = ScriptedDispatcher().also { server.dispatcher = it }
        dispatcher.historyFallback = { history(messages = row(7L)) }
        val controller = controller()
        main.run { controller.start() }
        await(controller) { it.ready }
        main.run { controller.stop() }
        awaitControllerIdle()
        dispatcher.clearArrivals()
        val gate = dispatcher.gateNextHistory(MockResponse().setBody(
            """{"messages":[],"hasMore":false,"mode":"ai","reactions":[{"messageId":7,"reaction":"😂","managerReaction":"👍"}]}""",
        ))
        main.run { controller.refresh() }
        try {
            dispatcher.awaitHistory()
            dispatcher.historyFallback = { MockResponse().setBody("""{"messageId":7,"reaction":"❤️"}""") }
            main.runSuspending { controller.setReaction(7, "❤️") }
            assertEquals("PUT", dispatcher.awaitHistory().method)
        } finally {
            gate.countDown()
        }
        awaitControllerIdle()
        val updated = controller.state.value.messages.single()
        assertEquals("❤️", updated.reaction)
        assertEquals("👍", updated.managerReaction)
    }

    @Test
    fun `события менеджера сохраняют цитату и снимают только указанную реакцию`() {
        val answer = ChatStreamEvent.from(SseEvent("manager_message",
            """{"messageId":9,"text":"Ответ","replyTo":{"id":8,"authorKind":"user","text":"Вопрос"},"reaction":"🙏","managerReaction":"👍"}""",
        ))
        check(answer is ChatStreamEvent.Manager)
        val message = answer.message
        assertEquals(MessageQuote(8, "user", "Вопрос"), message.replyTo)
        assertEquals("🙏", message.reaction)
        assertEquals("👍", message.managerReaction)
        val store = ChatStore()
        store.replaceAll(listOf(ChatMessage(
            role = "assistant", serverId = 9, content = "Ответ",
            reaction = message.reaction, managerReaction = message.managerReaction,
        )))
        val removeManager = ChatStreamEvent.from(SseEvent("reaction", """{"messageId":9,"managerReaction":null}"""))
        check(removeManager is ChatStreamEvent.Reaction)
        store.recordReactions(removeManager)
        assertNull(store.messages.single().managerReaction)
        assertEquals("🙏", store.messages.single().reaction)
        assertNull(ChatStreamEvent.from(SseEvent("reaction", """{"messageId":true,"reaction":"👍"}""")))
        assertNull(ChatStreamEvent.from(SseEvent("reaction", """{"messageId":9,"reaction":"unknown"}""")))
    }

    private val joinedRouting = """{"id":7,"role":"system","authorKind":"system","content":"Менеджер подключен","routingEvent":"manager_joined","createdAt":"2026-01-01T00:00:00.500+07:00"}"""
    private val resumedRouting = """{"id":8,"role":"system","authorKind":"system","content":"Чат передан ИИ","routingEvent":"ai_resumed","createdAt":"2026-01-01T00:01:00+07:00"}"""

    @Test
    fun `история не превращает отметки смены собеседника в рассылки с реакциями или цитатами`() {
        val dirty = JSONObject(joinedRouting).put("reaction", "🙏").put("managerReaction", "👍")
            .put("replyTo", JSONObject().put("id", 2).put("text", "Заявка").put("authorKind", "user"))
        val controller = started(messages = "$dirty,$resumedRouting")
        val rows = controller.state.value.messages
        assertEquals(listOf(RoutingEvent.ManagerJoined, RoutingEvent.AiResumed), rows.map { it.routingEvent })
        assertEquals(Instant.parse("2025-12-31T17:00:00.500Z").toEpochMilli(), rows.first().timestamp)
        rows.forEach {
            assertTrue(!it.isBroadcast && !it.supportsInteractions)
            assertNull(it.quote())
            assertNull(it.replyTo)
            assertNull(it.reaction)
            assertNull(it.managerReaction)
        }
        assertEquals(false, main.run { controller.sendReply("Ответ", emptyList(), 7) })
        assertTrue(main.runSuspending { runCatching { controller.setReaction(7, "👍") }.exceptionOrNull() } is MeerBotError.Cancelled)
        assertEquals(2, server.requestCount)
        assertNull(ChatStreamEvent.from(SseEvent("routing_event", joinedRouting.replace("manager_joined", "pending_escalation"))))
        assertNull(ChatStreamEvent.from(SseEvent("routing_event", joinedRouting.replace("system", "user"))))
    }

    @Test
    fun `повтор SSE и догон истории не дублируют отметки и не пропускают строки перед ними`() {
        val controller = started(messages = row(5))
        server.takeRequest()
        server.takeRequest()
        val joined = "event: routing_event\ndata: $joinedRouting\n\n"
        val resumed = "event: routing_event\ndata: $resumedRouting\n\n"
        server.enqueue(sse(metaFrame + joined + joined + resumed + joined + "data: [DONE]\n\n"))
        server.enqueue(history(messages = "${row(6)},$joinedRouting,$resumedRouting"))
        main.run { controller.send("Запрос") }
        await(controller) { it.lastServerMessageId == 8L }
        assertEquals("POST", server.takeRequest().method)
        val cursor = checkNotNull(server.takeRequest().requestUrl)
        assertEquals("5", cursor.queryParameter("since"))
        assertEquals("5", cursor.queryParameter("reactionIds"))
        assertEquals(listOf(5L, 6L, 7L, 8L), controller.store.messages.mapNotNull { it.serverId })
        assertEquals(ChatMode.Ai, controller.store.mode)
    }

    @Test
    fun `поздняя история не отменяет подключение менеджера из более свежего потока`() {
        val dispatcher = ScriptedDispatcher().also { server.dispatcher = it }
        val controller = controller()
        main.run { controller.start() }
        await(controller) { it.ready }
        main.run { controller.stop() }
        awaitControllerIdle()
        dispatcher.clearArrivals()
        val gate = dispatcher.gateNextHistory(history(mode = "ai"))
        main.run { controller.refresh() }
        try {
            dispatcher.awaitHistory()
            dispatcher.streamFallback = { sse(metaFrame + "event: routing_event\ndata: $joinedRouting\n\ndata: [DONE]\n\n") }
            dispatcher.historyFallback = { history(mode = "human", messages = joinedRouting) }
            main.run { controller.send("Вопрос") }
            await(controller) { it.mode == ChatMode.Human && it.lastServerMessageId == 7L }
        } finally {
            gate.countDown()
        }
        awaitControllerIdle()
        assertEquals(ChatMode.Human, controller.store.mode)
        assertEquals(1, controller.store.messages.count { it.serverId == 7L })
    }

    private fun receiptPage() = MockResponse().setBody(
        """{"conversationId":31,"unreadCount":6,"firstUnreadMessageId":1,"lastUnreadMessageId":9,
            "messages":[{"id":7,"role":"user","content":"Вопрос","isUnread":true},
            {"id":8,"role":"assistant","content":"Прочитано","isUnread":false,"visitorFirstReadAt":"2026-01-01T00:00:00Z"},
            {"id":9,"role":"assistant","authorKind":"manager","content":"Ответ","isUnread":true}],
            "mode":"human","hasMore":true}""",
    )

    // GET с since=9 возвращает только новые строки. hasMore хвоста относится к страницам до него.
    private fun receiptDelta() = MockResponse().setBody(
        """{"conversationId":31,"unreadCount":6,"firstUnreadMessageId":1,
           "lastUnreadMessageId":9,"messages":[],"mode":"human","hasMore":false}""",
    )

    private fun receiptResult() = MockResponse().setBody(
        """{"conversationId":31,"unreadCount":5,"firstUnreadMessageId":1,"lastUnreadMessageId":6,
            "receipts":[{"messageId":9,"firstReadAt":"2026-01-01T00:01:00Z"}]}""",
    )

    @Test
    fun `видимость проверяется относительно меньшей из высот сообщения и окна`() {
        assertTrue(halfVisible(30, 100, 80, 580))
        assertTrue(!halfVisible(29, 100, 80, 580))
        assertTrue(halfVisible(530, 100, 80, 580))
        assertTrue(!halfVisible(531, 100, 80, 580))
        assertTrue(halfVisible(330, 900, 80, 580))
        assertTrue(!halfVisible(331, 900, 80, 580))
        assertTrue(!halfVisible(100, 0, 80, 580))
        assertTrue(!halfVisible(100, 100, 80, 80))
    }

    @Test
    fun `получение счётчика и открытие экрана не подтверждают чтение`() {
        server.enqueue(register())
        server.enqueue(receiptPage())
        val controller = controller()
        main.runSuspending {
            controller.refreshReceipts()
            controller.awaitOpeningHistory()
            controller.markVisibleRead(31, setOf(9))
        }
        val loaded = checkNotNull(controller.readState.value)
        assertEquals(6, loaded.unreadCount)
        assertEquals(6, controller.readTracker.unreadCount.value)
        assertEquals(setOf(9L), loaded.unreadIds)
        assertEquals(setOf(8L), loaded.readIds)
        assertEquals(2, server.requestCount)
        server.enqueue(receiptPage())
        main.runSuspending {
            controller.startLatest()
            controller.awaitOpeningHistory()
            controller.markVisibleRead(32, setOf(9))
            controller.markVisibleRead(31, setOf(7, 8, 100))
            controller.onEnterBackground()
            controller.markVisibleRead(31, setOf(9))
        }
        main.run { controller.stop() }
        awaitControllerIdle()
        assertEquals(3, server.requestCount)
        assertEquals(6, controller.readTracker.unreadCount.value)
        assertEquals(loaded, controller.readState.value)
    }

    @Test
    fun `подтверждаем только видимую рассылку с серверной отметкой без технических событий и старых строк`() {
        server.enqueue(register())
        server.enqueue(MockResponse().setBody(
            """{"conversationId":31,"unreadCount":1,"firstUnreadMessageId":9,"lastUnreadMessageId":9,
               "messages":[$joinedRouting,$resumedRouting,
               {"id":9,"role":"system","authorKind":"system","content":"Новости","isBroadcast":true,"isUnread":true},
               {"id":10,"role":"system","authorKind":"system","content":"Маркер","isUnread":true},
               {"id":11,"role":"system","authorKind":"ai","content":"Ошибка","isBroadcast":true,"isUnread":true}],
               "mode":"ai","hasMore":false}""",
        ))
        val controller = controller()
        main.runSuspending { controller.startLatest(); controller.awaitOpeningHistory() }
        assertEquals(setOf(9L), controller.readState.value?.unconfirmedIds)
        assertEquals(setOf(9L), controller.readState.value?.unreadIds)
        assertEquals(1, controller.readTracker.unreadCount.value)
        assertEquals(2, server.requestCount)
        server.takeRequest()
        assertEquals("2", server.takeRequest().requestUrl?.queryParameter("receipts"))
        server.enqueue(MockResponse().setBody(
            """{"conversationId":31,"unreadCount":0,"firstUnreadMessageId":null,"lastUnreadMessageId":null,
               "receipts":[{"messageId":9,"firstReadAt":"2026-01-01T00:01:00Z"}]}""",
        ))
        main.run {
            controller.markVisibleRead(31, setOf(7, 8, 9, 10, 11))
            controller.markVisibleRead(31, setOf(9))
        }
        runBlocking { withTimeout(5000) { controller.readState.first { it?.unreadCount == 0 } } }
        main.run { controller.stop() }
        awaitControllerIdle()
        assertEquals(3, server.requestCount)
        val post = server.takeRequest()
        assertEquals("POST", post.method)
        assertEquals("/api/v1/mobile/messages/read?receipts=2", post.path)
        assertEquals("[9]", JSONObject(post.body.readUtf8()).getJSONArray("messageIds").toString())
        assertEquals(setOf(9L), controller.readState.value?.readIds)
        assertEquals(0, controller.readTracker.unreadCount.value)
    }

    @Test
    fun `повтор SSE рассылки разрешает прочтение один раз и не увеличивает серверный счётчик`() {
        server.enqueue(register())
        server.enqueue(receiptPage())
        val controller = controller()
        main.runSuspending { controller.startLatest(); controller.awaitOpeningHistory() }
        val broadcast = """{"messageId":10,"role":"system","author":"system","text":"Акция","isBroadcast":true}"""
        val event = "event: manager_message\ndata: $broadcast\n\n"
        server.enqueue(sse(metaFrame.replace(":3,", ":31,") + event + event + "data: [DONE]\n\n"))
        server.enqueue(receiptDelta())
        main.run { controller.send("Запрос") }
        await(controller) { state -> state.messages.any { it.serverId == 10L } && !state.sending }
        main.run { controller.stop() }
        awaitControllerIdle()
        assertEquals(1, controller.store.messages.count { it.serverId == 10L })
        assertEquals(setOf(9L, 10L), controller.readState.value?.unconfirmedIds)
        assertEquals(6, controller.readState.value?.unreadCount)
    }

    @Test
    fun `повторный показ и поздняя история не отзывают подтверждение прочтения`() {
        val dispatcher = ScriptedDispatcher().also { server.dispatcher = it }
        dispatcher.historyFallback = { receiptPage() }
        val controller = controller()
        main.runSuspending { controller.startLatest(); controller.awaitOpeningHistory() }
        dispatcher.clearArrivals()
        val gate = dispatcher.gateNextHistory(receiptDelta())
        main.run { controller.refresh() }
        try {
            assertEquals("GET", dispatcher.awaitHistory().method)
            dispatcher.historyFallback = { receiptResult() }
            main.run {
                controller.markVisibleRead(31, setOf(7, 8, 9))
                controller.markVisibleRead(31, setOf(9))
            }
            val post = dispatcher.awaitHistory()
            assertEquals("POST", post.method)
            assertEquals("/api/v1/mobile/messages/read?receipts=2", post.path)
            val json = JSONObject(post.body.readUtf8())
            assertEquals(31L, json.getLong("conversationId"))
            assertEquals("[9]", json.getJSONArray("messageIds").toString())
            runBlocking { withTimeout(5000) { controller.readState.first { it?.unreadCount == 5 } } }
            main.run { controller.markVisibleRead(31, setOf(9)) }
        } finally {
            gate.countDown()
        }
        main.run { controller.stop() }
        awaitControllerIdle()
        assertEquals(0, dispatcher.historyArrivalCount())
        val updated = checkNotNull(controller.readState.value)
        assertEquals(5, updated.unreadCount)
        assertEquals(5, controller.readTracker.unreadCount.value)
        assertTrue(updated.unreadIds.isEmpty())
        assertEquals(setOf(8L, 9L), updated.readIds)
    }

    @Test
    fun `сбой подтверждения сохраняет счётчик и очередь до следующего обновления`() {
        server.enqueue(register())
        server.enqueue(receiptPage())
        server.enqueue(ScriptedDispatcher.error(503, "unavailable"))
        val controller = controller()
        main.runSuspending {
            controller.startLatest()
            controller.awaitOpeningHistory()
            controller.markVisibleRead(31, setOf(9))
            controller.stop()
        }
        awaitControllerIdle()
        assertEquals(3, server.requestCount)
        assertEquals(6, controller.readState.value?.unreadCount)
        assertEquals(setOf(9L), controller.readState.value?.unconfirmedIds)
        server.enqueue(receiptDelta())
        server.enqueue(receiptResult())
        main.run { controller.refreshReceipts() }
        runBlocking { withTimeout(5000) { controller.readState.first { it?.unreadCount == 5 } } }
        awaitControllerIdle()
        assertEquals(5, server.requestCount)
        assertEquals(5, controller.readState.value?.unreadCount)
        assertEquals(setOf(8L, 9L), controller.readState.value?.readIds)
    }

    private fun row(id: Long, content: String = "m$id") =
        """{"id":$id,"role":"assistant","content":"$content","authorKind":"ai","createdAt":"2026-08-14T10:00:00.000Z"}"""

    @Test
    fun `последние сообщения загружаются одной страницей и кэш исключает старый аккаунт`() {
        val controller = controller()
        server.enqueue(register())
        server.enqueue(history(messages = (31L..60L).joinToString(",") { row(it) }, hasMore = true))
        main.run { controller.startLatest() }
        await(controller) { it.ready }
        assertEquals("/api/v1/mobile/register", server.takeRequest().path)
        assertEquals("/api/v1/mobile/messages?receipts=2&limit=30", server.takeRequest().path)
        server.enqueue(history(messages = (1L..30L).joinToString(",") { row(it) }))
        main.run { controller.loadOlder() }
        await(controller) { it.messages.size == 60 && !it.loadingOlder }
        assertEquals("/api/v1/mobile/messages?receipts=2&limit=30&before=31", server.takeRequest().path)
        main.run {
            controller.store.appendUserMessage("черновик")
            controller.stop()
        }
        val cache = controller.state.value
        assertEquals(31, cache.messages.size)
        assertEquals(31L, cache.messages.first().serverId)
        assertEquals("черновик", cache.messages.last().content)
        assertEquals(60L, cache.lastServerMessageId)
        assertTrue(cache.hasOlder)
        main.run { controller.resetForIdentityChange() }
        assertTrue(controller.state.value.messages.isEmpty())
    }

    @Test
    fun `ошибка первой страницы видна и повтор открывает ленту`() {
        val controller = controller()
        server.enqueue(register())
        server.enqueue(MockResponse().setResponseCode(500).setBody("{}"))
        main.run { controller.startLatest() }
        await(controller) { it.connectionError != null }
        server.enqueue(history(messages = row(70)))
        main.run { controller.startLatest() }
        await(controller) { it.ready }
        assertEquals(70L, controller.state.value.messages.single().serverId)
        assertEquals(3, server.requestCount)
    }

    @Test
    fun `старт грузит только хвост из трёх сообщений и запоминает что выше есть старее`() {
        val controller = started(messages = listOf(row(8), row(9), row(10)).joinToString(","), hasMore = true)

        assertTrue(controller.state.value.hasOlder)
        server.takeRequest()
        val path = server.takeRequest().path!!
        assertTrue(path.contains("limit=${ChatController.INITIAL_HISTORY_LIMIT}"))
        assertTrue(!path.contains("since") && !path.contains("before"))
    }

    @Test
    fun `подгрузка старых ставит страницу над лентой и не трогает курсор догона`() {
        val controller = started(messages = listOf(row(8), row(9), row(10)).joinToString(","), hasMore = true)
        server.enqueue(history(messages = listOf(row(6), row(7)).joinToString(","), hasMore = false))

        main.run { controller.loadOlder() }
        await(controller) { !it.loadingOlder && it.messages.size == 5 }

        val state = controller.state.value
        assertEquals(listOf(6L, 7L, 8L, 9L, 10L), state.messages.map { it.serverId })
        assertEquals(10L, state.lastServerMessageId)
        assertTrue(!state.hasOlder)
        server.takeRequest()
        server.takeRequest()
        val path = server.takeRequest().path!!
        assertTrue(path.contains("before=8"))
        assertTrue(path.contains("limit=${ChatController.OLDER_PAGE_LIMIT}"))
    }

    /** Знак из хвоста применяется и к своим сообщениям старой страницы; страница без поля его не снимает. */
    @Test
    fun `подгрузка старых получает флаг прочтения поддержкой`() {
        fun user(id: Long) = """{"id":$id,"role":"user","content":"u$id","createdAt":"2026-08-14T10:00:00.000Z"}"""
        server.enqueue(register())
        server.enqueue(MockResponse().setBody(
            """{"messages":[${row(8)},${user(9)},${row(10)}],"hasMore":true,"mode":"human","supportReadThroughId":9}"""
        ))
        val controller = controller(apiClient())
        main.run { controller.start() }
        await(controller) { it.ready }
        assertEquals(9L, controller.state.value.supportReadThroughId)
        server.enqueue(history(mode = "human", messages = listOf(user(6), row(7)).joinToString(",")))

        main.run { controller.loadOlder() }
        await(controller) { !it.loadingOlder && it.messages.size == 5 }

        val state = controller.state.value
        assertEquals(listOf(6L, 9L), state.messages.filter { it.readBySupport }.map { it.serverId })
        assertEquals(9L, state.supportReadThroughId)
    }

    @Test
    fun `ошибка подгрузки старых видна экрану и не трогает ленту`() {
        val controller = started(messages = listOf(row(8), row(9), row(10)).joinToString(","), hasMore = true)
        server.enqueue(MockResponse().setResponseCode(500).setBody("{}"))

        main.run { controller.loadOlder() }
        await(controller) { it.olderFailed }

        val state = controller.state.value
        assertTrue(!state.loadingOlder)
        assertTrue(state.hasOlder)
        assertEquals(listOf(8L, 9L, 10L), state.messages.map { it.serverId })
    }

    @Test
    fun `без старых сообщений подгрузка в сеть не ходит`() {
        val controller = started(messages = row(8), hasMore = false)

        // Отказ синхронный: запрос не запускается вовсе (поллинг живёт в той же области,
        // поэтому «дождаться простоя» здесь нечем — проверяем сразу после вызова).
        main.run { controller.loadOlder() }

        assertTrue(!controller.state.value.loadingOlder)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `режим диалога приходит из истории`() {
        val controller = started(mode = "human")

        assertEquals(ChatMode.Human, controller.state.value.mode)
    }

    /**
     * Экран открыли повторно внутри живого процесса. Рукопожатия второй раз быть не должно
     * (каждое — новый jti в allowlist), но лента ОБЯЗАНА догнаться: пока экран был закрыт,
     * менеджер мог ответить. До 0.2.4 здесь стоял молчаливый выход, и ответ не появлялся
     * до перезапуска приложения.
     */
    @Test
    fun `повторное открытие экрана догоняет ленту без второго рукопожатия`() {
        val controller = started()
        server.enqueue(
            history(
                messages = """{"id":9,"role":"assistant","content":"я тут","authorKind":"manager","authorName":"Роман","createdAt":"2026-08-25T10:00:00.000Z"}""",
            ),
        )

        main.run { controller.start() }
        await(controller) { it.messages.any { m -> m.content == "я тут" } }

        assertEquals("/api/v1/mobile/register", server.takeRequest().path)
        assertTrue(server.takeRequest().path!!.startsWith("/api/v1/mobile/messages"))
        // Третий запрос — догон, а не второе рукопожатие.
        assertTrue(server.takeRequest().path!!.startsWith("/api/v1/mobile/messages"))
        assertEquals(3, server.requestCount)
    }

    @Test
    fun `ответ стримится в ленту и снимает признак отправки`() {
        val controller = started()
        server.enqueue(
            sse(
                metaFrame +
                    "data: {\"choices\":[{\"delta\":{\"content\":\"Здрав\"}}]}\n\n" +
                    "data: {\"choices\":[{\"delta\":{\"content\":\"ствуйте\"}}]}\n\n" +
                    "data: [DONE]\n\n"
            )
        )

        main.run { controller.send("привет") }

        await(controller) { !it.sending && it.messages.size == 2 }
        val state = controller.state.value
        assertEquals("привет", state.messages[0].content)
        assertEquals("Здравствуйте", state.messages[1].content)
        assertTrue(!state.messages[1].streaming)
        assertNull(state.connectionError)
        // Диалог из meta доступен хосту — чтобы он не будил пушем открытый на экране тред.
        assertEquals(3L, controller.conversationId)
    }

    @Test
    fun `отправка с вложением грузит файл и шлёт uploadId`() {
        val controller = started()
        server.enqueue(
            MockResponse().setBody(
                """{"uploadId":"up_1","status":"ready","kind":"image","mime":"image/png","fileName":"a.png","size":3}"""
            )
        )
        server.enqueue(sse(metaFrame + "data: {\"choices\":[{\"delta\":{\"content\":\"вижу\"}}]}\n\ndata: [DONE]\n\n"))

        main.run {
            controller.send(
                "смотрите",
                listOf(OutgoingAttachment(byteArrayOf(1, 2, 3), "a.png", "image/png")),
            )
        }

        await(controller) { !it.sending && it.messages.any { m -> m.content == "вижу" } }
        // Оптимистичная строка пользователя несёт ЛОКАЛЬНОЕ вложение (рисуется из кэша).
        val user = controller.state.value.messages.first { it.role == "user" }
        assertEquals("смотрите", user.content)
        assertEquals(1, user.attachments.size)
        assertTrue(user.attachments.single().isLocal)
        assertEquals("image", user.attachments.single().kind)

        server.takeRequest() // рукопожатие
        server.takeRequest() // история старта
        val upload = server.takeRequest()
        assertEquals("/api/v1/mobile/upload", upload.path)
        val stream = server.takeRequest()
        assertEquals("/api/v1/mobile/chat/stream", stream.path)
        val body = JSONObject(stream.body.readUtf8())
        assertEquals("смотрите", body.getString("message"))
        assertEquals("up_1", body.getJSONArray("uploadIds").getString(0))
    }

    @Test
    fun `повтор первой из двух ошибок сохраняет её цитату файл и ключ даже после нового сбоя`() {
        val controller = started(messages = row(7) + "," + row(8))
        server.takeRequest()
        server.takeRequest()

        fun attempt(source: Long, retryId: String? = null, succeed: Boolean = false): String {
            val file = OutgoingAttachment("file-$source".toByteArray(), "$source.png", "image/png")
            val uploadId = java.util.UUID.nameUUIDFromBytes("$source:$retryId:$succeed".toByteArray()).toString()
            server.enqueue(MockResponse().setBody(
                """{"uploadId":"$uploadId","status":"ready","kind":"image","mime":"image/png","fileName":"$source.png","size":6}"""
            ))
            if (succeed) {
                server.enqueue(sse("data: {\"choices\":[{\"delta\":{\"content\":\"готово\"}}]}\n\ndata: [DONE]\n\n"))
                server.enqueue(history())
            } else if (retryId == null) {
                server.enqueue(ScriptedDispatcher.error(502, "bad_gateway"))
            } else {
                // Истёкшая загрузка не теряет байты: новый повтор получает другой uploadId.
                server.enqueue(ScriptedDispatcher.error(400, "attachment_not_found"))
            }
            main.run {
                if (retryId == null) {
                    assertTrue(controller.sendReply("ответ", listOf(file), source))
                } else {
                    assertTrue(controller.retryMessage(retryId))
                    assertEquals(false, controller.retryMessage(retryId))
                }
            }
            await(controller) { state ->
                !state.sending && if (succeed) state.messages.any { it.content == "готово" } else state.retryable != null
            }
            val upload = server.takeRequest()
            assertEquals("/api/v1/mobile/upload", upload.path)
            assertTrue(upload.body.readUtf8().contains("file-$source"))
            val request = server.takeRequest()
            assertEquals("/api/v1/mobile/chat/stream", request.path)
            val body = JSONObject(request.body.readUtf8())
            assertEquals(source, body.getLong("replyToMessageId"))
            assertEquals(uploadId, body.getJSONArray("uploadIds").getString(0))
            return body.getString("clientMessageId")
        }

        val first = attempt(7)
        val second = attempt(8)
        assertTrue(first != second)
        assertEquals(false, main.run { controller.retryMessage("несуществующая строка") })
        assertEquals(first, attempt(7, first))
        assertEquals(first, attempt(7, first, succeed = true))
        val messages = controller.state.value.messages.filter { it.role == "user" }
        assertEquals(2, messages.size)
        assertEquals(second, messages.single { it.failed }.id)
        assertEquals(8L, messages.single { it.failed }.replyTo?.id)
        assertEquals(false, main.run { controller.retryMessage(first) })
    }

    @Test
    fun `сбой загрузки вложения не теряет сообщение и разрешает повтор`() {
        val controller = started()
        server.enqueue(MockResponse().setResponseCode(415).setBody("""{"error":{"code":"mime_not_allowed","message":"no"}}"""))

        main.run {
            controller.send(
                "файл",
                listOf(OutgoingAttachment(byteArrayOf(9), "bad.exe", "application/octet-stream")),
            )
        }

        await(controller) { it.retryable != null }
        val state = controller.state.value
        assertEquals("файл", state.retryable)
        assertNotNull(state.connectionError)
        val user = state.messages.first { it.role == "user" }
        assertTrue("сообщение помечено недоставленным", user.failed)
        // Вложение осталось на строке — при повторе его не надо выбирать заново.
        assertEquals(1, user.attachments.size)
        assertTrue(!state.sending)
    }

    @Test
    fun `обрыв помечает сообщение недоставленным и разрешает повтор`() {
        val controller = started()
        server.enqueue(
            sse("data: {\"choices\":[{\"delta\":{\"content\":\"нача\"}}]}\n\n")
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
        )

        main.run { controller.send("привет") }

        // Ждём именно `retryable`, а не баннер ошибки: `handleFailure` ставит ошибку СРАЗУ,
        // а пометку недоставленного и текст для повтора — только после сверки с сервером.
        await(controller) { it.retryable != null }
        val state = controller.state.value
        assertEquals("привет", state.retryable)
        assertNotNull(state.connectionError)
        assertTrue(state.messages.first { it.role == "user" }.failed)
        assertTrue(!state.sending)
    }

    /**
     * Сервер не прислал `meta` — диалог не открыт, сообщение до него не дошло. Запрос истории
     * здесь ничего не решил бы (паритет с iOS).
     */
    @Test
    fun `обрыв до открытия диалога историю не запрашивает`() {
        val dispatcher = ScriptedDispatcher().also { server.dispatcher = it }
        val controller = controller()
        main.run { controller.start() }
        await(controller) { it.ready }
        dispatcher.clearArrivals()
        dispatcher.streamFallback = { ScriptedDispatcher.error(502, "bad_gateway") }

        main.run { controller.send("привет") }

        await(controller) { it.retryable != null }
        assertEquals(0, dispatcher.historyArrivalCount())
        assertTrue(controller.state.value.messages.single().failed)
    }

    @Test
    fun `повтор доводит ответ и снимает пометку`() {
        val controller = started()
        server.enqueue(
            sse("data: {\"choices\":[{\"delta\":{\"content\":\"x\"}}]}\n\n")
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
        )
        server.enqueue(sse("data: {\"choices\":[{\"delta\":{\"content\":\"готово\"}}]}\n\ndata: [DONE]\n\n"))
        main.run { controller.send("привет") }
        await(controller) { it.retryable != null }

        main.run { controller.retry() }

        await(controller) { !it.sending && it.messages.any { m -> m.content == "готово" } }
        val state = controller.state.value
        assertTrue(state.messages.none { it.failed })
        assertNull(state.retryable)
        // Сообщение пользователя переиспользовано, а не продублировано.
        assertEquals(1, state.messages.count { it.role == "user" })
    }

    /**
     * Сообщение ушло, хотя отправка кончилась ошибкой: догон узнал эхо и снял пометку. «Повторить»
     * по устаревшему состоянию (свой UI хоста) раньше падал в `send(text)` и слал доставленное
     * второй раз — дубль в треде и второй платный ответ модели.
     */
    @Test
    fun `повтор доставленного по эху сообщения ничего не отправляет`() {
        val dispatcher = ScriptedDispatcher().also { server.dispatcher = it }
        val api = apiClient()
        val controller = controller(api)
        main.run { controller.start() }
        await(controller) { it.ready }
        api.rememberConversationId(3)
        dispatcher.streamFallback = { ScriptedDispatcher.error(502, "bad_gateway") }
        main.run { controller.send("привет") }
        await(controller) { it.retryable != null }

        dispatcher.historyFallback = {
            ScriptedDispatcher.history(messages = """{"id":7,"role":"user","content":"привет","createdAt":"${iso()}"}""")
        }
        main.run { controller.refresh() }
        await(controller) { s -> s.messages.single { it.role == "user" }.serverId == 7L }
        assertNull(controller.state.value.retryable)

        dispatcher.clearArrivals()
        main.run { controller.store.setRetryable("привет") }
        main.run { controller.retry() }

        val state = controller.state.value
        assertTrue(!state.sending)
        assertNull(state.retryable)
        assertEquals(1, state.messages.count { it.role == "user" })
        main.run { controller.stop() }
        awaitControllerIdle()
        assertEquals(0, dispatcher.streamArrivalCount())
    }

    /** Недоставленное повторяется ровно один раз, двойной тап второй отправки не делает. */
    @Test
    fun `повтор недоставленного отправляет его ровно один раз`() {
        val dispatcher = ScriptedDispatcher().also { server.dispatcher = it }
        val controller = controller()
        main.run { controller.start() }
        await(controller) { it.ready }
        dispatcher.streamFallback = { ScriptedDispatcher.error(502, "bad_gateway") }
        main.run { controller.send("привет") }
        await(controller) { it.retryable != null }

        dispatcher.clearArrivals()
        val gate = dispatcher.gateNextStream(ScriptedDispatcher.sse(answerStream))
        main.run { controller.retry() }
        main.run { controller.retry() }
        assertEquals("привет", JSONObject(dispatcher.awaitStream().body.readUtf8()).getString("message"))
        gate.countDown()
        await(controller) { s -> !s.sending && s.messages.any { it.content == "Здравствуйте" } }
        main.run { controller.stop() }
        awaitControllerIdle()

        assertEquals(0, dispatcher.streamArrivalCount())
        val state = controller.state.value
        assertEquals(1, state.messages.count { it.role == "user" })
        assertTrue(state.messages.none { it.failed })
        assertNull(state.retryable)
    }

    @Test
    fun `серверная история заменяет ленту после обрыва`() {
        val controller = started()
        server.enqueue(brokenStream(metaFrame))
        // Сервер успел дописать ответ, пока рвалось соединение.
        server.enqueue(
            history(
                messages = """{"id":1,"role":"user","content":"привет","createdAt":"${iso()}"},
                   {"id":2,"role":"assistant","content":"ответ дописан","createdAt":"${iso()}"}"""
            )
        )

        main.run { controller.send("привет") }

        // Ждём итог сверки, а не появление серверного ответа: слияние истории и уборка
        // недописанного пузыря («нача») — два шага, и между ними в ленте три строки.
        await(controller) { s ->
            s.messages.any { it.content == "ответ дописан" } && s.messages.none { it.content == "нача" }
        }
        val state = controller.state.value
        assertEquals(2, state.messages.size)
        assertTrue(state.messages.none { it.failed })
    }

    @Test
    fun `ответ менеджера в истории не выглядит ответом ИИ`() {
        val controller = started(
            mode = "human",
            messages = """{"id":9,"role":"assistant","content":"уже смотрю","authorName":"Марат","createdAt":"2026-08-14T10:00:00.000Z"}"""
        )

        val message = controller.state.value.messages.single()
        assertEquals("manager", message.author)
        assertEquals("Марат", message.authorName)
    }

    /**
     * Менеджер без подписи (учётка без ФИО) — тоже менеджер.
     *
     * Правило «есть имя → человек» ломалось на таком ответе: пользователь видел живого
     * оператора как бота. Дискриминатор теперь машинный (`authorKind`), имя — только для UI.
     */
    @Test
    fun `менеджер без имени всё равно менеджер`() {
        val controller = started(
            mode = "human",
            messages = """{"id":9,"role":"assistant","content":"уже смотрю","authorKind":"manager","createdAt":"2026-08-14T10:00:00.000Z"}"""
        )

        val message = controller.state.value.messages.single()
        assertEquals("manager", message.author)
        assertNull(message.authorName)
    }

    /** Старая сборка платформы поля не отдаёт — прежнее правило по имени остаётся в силе. */
    @Test
    fun `история без authorKind читается по прежнему правилу`() {
        val controller = started(
            mode = "ai",
            messages = """{"id":9,"role":"assistant","content":"ответ","createdAt":"2026-08-14T10:00:00.000Z"}"""
        )

        assertEquals("ai", controller.state.value.messages.single().author)
    }

    /** Отказ в закрытом диалоге синхронный: ни сообщения, ни задачи, ни запроса. */
    @Test
    fun `в закрытом диалоге отправка не уходит`() {
        val controller = started(mode = "closed")

        main.run { controller.send("привет") }

        assertEquals(ChatMode.Closed, controller.state.value.mode)
        assertTrue(controller.state.value.messages.isEmpty())
        assertTrue(!controller.state.value.sending)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `refresh подтягивает ответ менеджера, пришедший вне потока`() {
        // Ответ менеджера доезжает вебхуком до бэкенда интегратора, тот будит приложение —
        // и приложение зовёт refresh(). Своей доставки у SDK нет.
        val controller = started()
        server.enqueue(
            history(
                mode = "human",
                messages = """{"id":5,"role":"assistant","content":"вам ответил менеджер","authorName":"Марат","createdAt":"2026-08-14T10:00:00.000Z"}"""
            )
        )

        main.run { controller.refresh() }

        await(controller) { it.messages.any { m -> m.content == "вам ответил менеджер" } }
        assertEquals(ChatMode.Human, controller.state.value.mode)
    }

    // ─── Смена пользователя ───────────────────────────────────────────────────────────────

    private val previousUserMessage =
        """{"id":7,"role":"user","content":"мой номер заказа 123","createdAt":"2026-08-14T10:00:00.000Z"}"""

    /**
     * Следующий человек на телефоне не должен видеть переписку прежнего — ни до ответа сервера,
     * ни после: пустая история нового треда оставляет ленту пустой, а не возвращает старую.
     */
    @Test
    fun `выход очищает ленту и проходит рукопожатие заново`() {
        val api = apiClient()
        val controller = started(messages = previousUserMessage, client = api)
        assertEquals(1, controller.state.value.messages.size)

        api.logout()
        main.run { controller.resetForIdentityChange() }

        assertTrue(controller.state.value.messages.isEmpty())
        assertTrue(!controller.state.value.ready)

        server.enqueue(register())
        server.enqueue(history())
        await(controller) { it.ready }

        assertTrue(controller.state.value.messages.isEmpty())
        assertEquals("/api/v1/mobile/register", server.takeRequest().path)
        assertTrue(server.takeRequest().path!!.startsWith("/api/v1/mobile/messages"))
        val reRegister = server.takeRequest()
        assertEquals("/api/v1/mobile/register", reRegister.path)
        assertTrue(JSONObject(reRegister.body.readUtf8()).getBoolean("logout"))
    }

    @Test
    fun `приветствие хоста переживает смену пользователя`() {
        val controller = started(messages = previousUserMessage)
        main.run { controller.store.setGreeting("Чем помочь?") }
        main.run { controller.setDraft("черновик прежнего") }
        main.run { controller.stop() }

        main.run { controller.resetForIdentityChange() }

        val state = controller.state.value
        assertEquals("Чем помочь?", state.greeting)
        assertEquals("", state.draft)
        assertEquals(0L, state.lastServerMessageId)
    }

    @Test
    fun `смена пользователя при закрытом экране не ходит в сеть`() {
        val api = apiClient()
        val controller = started(messages = previousUserMessage, client = api)
        main.run { controller.stop() }
        awaitControllerIdle()
        val afterStop = server.requestCount

        api.logout()
        main.run { controller.resetForIdentityChange() }

        // Ни одной живой задачи сразу после вызова: рукопожатие, запусти его сброс, уже было бы
        // в scope. Пауза тут не нужна и ничего бы не доказала.
        assertTrue(scope.coroutineContext.job.children.none { it.isActive })
        assertEquals(afterStop, server.requestCount)
        assertTrue(controller.state.value.messages.isEmpty())
        assertTrue(!controller.state.value.ready)
    }

    /**
     * Догон ушёл до выхода, страница прежнего пользователя пришла после. Отмены задачи здесь
     * мало: `refresh()` запускает догон без хранимого `Job`. Порядок задан воротами сервера:
     * запрос долетел → сменился пользователь → ответ отпущен.
     */
    @Test
    fun `страница, запрошенная до смены пользователя, в ленту не попадает`() {
        val dispatcher = ScriptedDispatcher().also { server.dispatcher = it }
        val controller = controller()
        main.run { controller.start() }
        await(controller) { it.ready }
        main.run { controller.stop() }
        awaitControllerIdle()
        dispatcher.clearArrivals()
        val gate = dispatcher.gateNextHistory(history(messages = previousUserMessage))

        main.run { controller.refresh() }
        dispatcher.awaitHistory()
        main.run { controller.resetForIdentityChange() }
        gate.countDown()
        awaitControllerIdle()

        assertTrue(controller.state.value.messages.isEmpty())
    }

    /**
     * Хост сменил токен дважды через публичный `ApiClient.setIdentityToken`, пока шла отправка:
     * поколение клиента сменилось, а эпоха контроллера — нет (её двигает только
     * `MeerBot.identify` через сброс ленты). Рукопожатие исчерпало попытки. Сообщение не ушло —
     * пользователь обязан это увидеть и повторить, а не потерять его молча. Через `MeerBot`
     * этот путь недостижим: там каждая смена identity, кроме свежего токена того же человека,
     * двигает и эпоху.
     */
    @Test
    fun `исчерпанное рукопожатие без смены пользователя помечает сообщение недоставленным`() {
        val dispatcher = ScriptedDispatcher().also { server.dispatcher = it }
        val api = apiClient()
        val controller = controller(api)
        main.run { controller.start() }
        await(controller) { it.ready }
        dispatcher.clearArrivals()
        api.setIdentityToken("token-2")
        val first = dispatcher.gateNextRegister()
        val second = dispatcher.gateNextRegister()

        main.run { controller.send("привет") }
        dispatcher.awaitRegister()
        api.setIdentityToken("token-3")
        first.countDown()
        dispatcher.awaitRegister()
        api.setIdentityToken("token-4")
        second.countDown()

        await(controller) { it.retryable != null }
        val state = controller.state.value
        assertEquals("привет", state.retryable)
        assertEquals("cancelled", state.connectionError?.code)
        assertEquals(Res.string.meerbot_err_cancelled, state.connectionError?.messageRes)
        assertTrue(state.messages.single { it.role == "user" }.failed)
        assertTrue(!state.sending)
    }

    // ─── Отправка до прихода стартовой истории ────────────────────────────────────────────

    /** Прошлый тред: стартовая история приносит его целиком. */
    private val earlierThread =
        """{"id":5,"role":"user","content":"старый вопрос","createdAt":"2026-08-14T10:00:00.000Z"},
           {"id":6,"role":"assistant","content":"старый ответ","createdAt":"2026-08-14T10:00:01.000Z"}"""

    /** Догон после отправки: сервер отдаёт то же сообщение и ответ уже со своими id. */
    private fun echoPage() =
        """{"id":7,"role":"user","content":"привет","createdAt":"${iso()}"},
           {"id":8,"role":"assistant","content":"Здравствуйте","createdAt":"${iso()}"}"""

    private val answerStream =
        "data: {\"choices\":[{\"delta\":{\"content\":\"Здравствуйте\"}}]}\n\ndata: [DONE]\n\n"

    /**
     * Человек открыл чат и сразу написал, а стартовая история ещё в пути. Порядок задан
     * воротами: история долетела до сервера → отправка ушла → история отпущена, пока сообщение
     * ещё отправляется. До правки история заменяла ленту целиком, и сообщение пропадало с экрана.
     */
    @Test
    fun `сообщение, отправленное до прихода истории, не пропадает и не двоится после эха`() {
        val dispatcher = ScriptedDispatcher().also { server.dispatcher = it }
        val historyGate = dispatcher.gateNextHistory(ScriptedDispatcher.history(messages = earlierThread))
        val streamGate = dispatcher.gateNextStream(ScriptedDispatcher.sse(answerStream))
        val controller = controller()

        main.run { controller.start() }
        dispatcher.awaitHistory()
        main.run { controller.send("привет") }
        dispatcher.awaitStream()
        historyGate.countDown()
        await(controller) { it.ready }

        val applied = controller.state.value
        assertTrue(applied.sending)
        assertEquals(listOf("старый вопрос", "старый ответ", "привет", ""), applied.messages.map { it.content })
        val local = applied.messages[2]
        assertNull(local.serverId)
        assertTrue(applied.messages[3].streaming)

        dispatcher.historyFallback = { ScriptedDispatcher.history(messages = echoPage()) }
        streamGate.countDown()
        await(controller) { s -> !s.sending && s.messages.any { it.serverId == 8L } }

        val state = controller.state.value
        assertEquals(listOf("старый вопрос", "старый ответ", "привет", "Здравствуйте"), state.messages.map { it.content })
        assertEquals(listOf(5L, 6L, 7L, 8L), state.messages.map { it.serverId })
        assertEquals(local.id, state.messages[2].id)
        assertEquals(8L, state.lastServerMessageId)
    }

    /** Недоставленное сообщение с «Повторить» переживает стартовую историю и повтор не двоит его. */
    @Test
    fun `недоставленное до прихода истории сообщение остаётся с повтором`() {
        val dispatcher = ScriptedDispatcher().also { server.dispatcher = it }
        val historyGate = dispatcher.gateNextHistory(ScriptedDispatcher.history(messages = earlierThread))
        dispatcher.streamFallback = { ScriptedDispatcher.error(500, "internal") }
        val controller = controller()

        main.run { controller.start() }
        dispatcher.awaitHistory()
        main.run { controller.send("привет") }
        await(controller) { it.retryable != null }
        historyGate.countDown()
        await(controller) { it.ready }

        val applied = controller.state.value
        assertEquals(listOf("старый вопрос", "старый ответ", "привет"), applied.messages.map { it.content })
        assertTrue(applied.messages.last().failed)
        assertNull(applied.messages.last().serverId)
        assertEquals("привет", applied.retryable)

        dispatcher.streamFallback = { ScriptedDispatcher.sse(answerStream) }
        dispatcher.historyFallback = { ScriptedDispatcher.history(messages = echoPage()) }
        main.run { controller.retry() }
        await(controller) { s -> !s.sending && s.messages.any { it.serverId == 8L } }

        val state = controller.state.value
        assertEquals(listOf("старый вопрос", "старый ответ", "привет", "Здравствуйте"), state.messages.map { it.content })
        assertTrue(state.messages.none { it.failed })
        assertNull(state.retryable)
    }

    /**
     * Отправка дошла до сервера раньше, чем он собрал стартовую историю: эхо уже в ней. Эхо
     * промоутит своё сообщение, дубля нет, id пузыря прежний.
     */
    @Test
    fun `эхо сообщения в стартовой истории не двоит его`() {
        val dispatcher = ScriptedDispatcher().also { server.dispatcher = it }
        val echoOnly = """{"id":7,"role":"user","content":"привет","createdAt":"${iso()}"}"""
        val historyGate = dispatcher.gateNextHistory(ScriptedDispatcher.history(messages = "$earlierThread, $echoOnly"))
        val streamGate = dispatcher.gateNextStream(ScriptedDispatcher.sse(answerStream))
        val controller = controller()

        main.run { controller.start() }
        dispatcher.awaitHistory()
        main.run { controller.send("привет") }
        dispatcher.awaitStream()
        val localId = controller.state.value.messages.single { it.role == "user" }.id
        historyGate.countDown()
        await(controller) { it.ready }

        val applied = controller.state.value
        assertEquals(listOf("старый вопрос", "старый ответ", "привет", ""), applied.messages.map { it.content })
        assertEquals(localId, applied.messages[2].id)
        assertEquals(7L, applied.messages[2].serverId)
        assertTrue(applied.messages[3].streaming)

        dispatcher.historyFallback = { ScriptedDispatcher.history(messages = echoPage()) }
        streamGate.countDown()
        await(controller) { s -> !s.sending && s.messages.any { it.serverId == 8L } }

        val state = controller.state.value
        assertEquals(listOf(5L, 6L, 7L, 8L), state.messages.map { it.serverId })
        assertEquals(localId, state.messages[2].id)
    }

    /** Вчерашний тред с тем же текстом, что отправляется сейчас. */
    private fun yesterdayThread() =
        """{"id":5,"role":"user","content":"да","createdAt":"${iso(System.currentTimeMillis() - DAY_MS)}"},
           {"id":6,"role":"assistant","content":"Хорошо","createdAt":"${iso(System.currentTimeMillis() - DAY_MS + 1_000)}"}"""

    /**
     * «Да» отправлено до прихода стартовой истории, в истории — вчерашнее «да» с ответом. До
     * правки вчерашняя строка забирала новое сообщение (и сама пропадала из ленты), а настоящее
     * эхо после ответа вставало вторым «да».
     */
    @Test
    fun `вчерашнее сообщение с тем же текстом — не эхо`() {
        val dispatcher = ScriptedDispatcher().also { server.dispatcher = it }
        val historyGate = dispatcher.gateNextHistory(ScriptedDispatcher.history(messages = yesterdayThread()))
        val streamGate = dispatcher.gateNextStream(
            ScriptedDispatcher.sse("data: {\"choices\":[{\"delta\":{\"content\":\"Отлично\"}}]}\n\ndata: [DONE]\n\n"),
        )
        val controller = controller()

        main.run { controller.start() }
        dispatcher.awaitHistory()
        main.run { controller.send("да") }
        dispatcher.awaitStream()
        historyGate.countDown()
        await(controller) { it.ready }

        val applied = controller.state.value
        assertEquals(listOf("да", "Хорошо", "да", ""), applied.messages.map { it.content })
        assertEquals(listOf(5L, 6L, null, null), applied.messages.map { it.serverId })
        val localId = applied.messages[2].id

        val echo = """{"id":40,"role":"user","content":"да","createdAt":"${iso()}"},
                      {"id":41,"role":"assistant","content":"Отлично","createdAt":"${iso()}"}"""
        dispatcher.historyFallback = { ScriptedDispatcher.history(messages = "${yesterdayThread()}, $echo") }
        streamGate.countDown()
        await(controller) { s -> !s.sending && s.messages.any { it.serverId == 41L } }

        val state = controller.state.value
        assertEquals(listOf("да", "Хорошо", "да", "Отлично"), state.messages.map { it.content })
        assertEquals(listOf(5L, 6L, 40L, 41L), state.messages.map { it.serverId })
        assertEquals(localId, state.messages[2].id)
    }

    /**
     * Обрыв после открытия диалога, сообщение до сервера не дошло. История приносит вчерашнее
     * «да» и ответ после него — до правки это засчитывалось доставкой по id вчерашней строки:
     * «Повторить» не появлялся, и сообщение терялось молча.
     */
    @Test
    fun `обрыв со вчерашним сообщением того же текста оставляет «Повторить»`() {
        val dispatcher = ScriptedDispatcher().also { server.dispatcher = it }
        val historyGate = dispatcher.gateNextHistory(ScriptedDispatcher.history(messages = yesterdayThread()))
        dispatcher.historyFallback = { ScriptedDispatcher.history(messages = yesterdayThread()) }
        dispatcher.streamFallback = { brokenStream(metaFrame) }
        val controller = controller()

        main.run { controller.start() }
        dispatcher.awaitHistory()
        main.run { controller.send("да") }
        await(controller) { it.retryable != null }
        historyGate.countDown()
        await(controller) { it.ready }

        val state = controller.state.value
        assertEquals("да", state.retryable)
        // Частично полученный ответ («нача») не выбрасывается — он остаётся под сообщением.
        assertEquals(listOf("да", "Хорошо", "да", "нача"), state.messages.map { it.content })
        assertEquals(listOf(5L, 6L, null, null), state.messages.map { it.serverId })
        assertTrue(state.messages[2].failed)
    }

    /**
     * Обрыв ДО того, как сервер записал сообщение, а история кончается прошлым ответом бота.
     * До правки это считалось «ответ дописан», лента заменялась, и сообщение пропадало без
     * «Повторить».
     */
    @Test
    fun `обрыв до записи сообщения не принимается за доставку`() {
        val api = apiClient()
        val controller = started(client = api)
        // Диалог уже открыт прошлым потоком — иначе история после обрыва не запрашивается.
        api.rememberConversationId(3)
        // Отказ шлюза, а не обрыв сокета: обрыв сразу после запроса OkHttp молча повторяет,
        // и повтор забрал бы из очереди следующий ответ — историю — как тело потока.
        server.enqueue(ScriptedDispatcher.error(502, "bad_gateway"))
        server.enqueue(history(messages = earlierThread))

        main.run { controller.send("привет") }

        await(controller) { it.retryable != null }
        val state = controller.state.value
        assertEquals(listOf("старый вопрос", "старый ответ", "привет"), state.messages.map { it.content })
        assertTrue(state.messages.last().failed)
        assertEquals("привет", state.retryable)
    }

    /**
     * Плановый рестарт сервера посреди ответа, сервер ответ дописал. История вливается, а не
     * заменяет ленту, — недописанный пузырь не должен остаться рядом с серверной версией.
     */
    @Test
    fun `рестарт сервера посреди ответа не двоит ответ`() {
        val dispatcher = ScriptedDispatcher().also { server.dispatcher = it }
        val controller = controller()
        main.run { controller.start() }
        await(controller) { it.ready }
        dispatcher.historyFallback = { ScriptedDispatcher.history(messages = echoPage()) }
        dispatcher.streamFallback = {
            ScriptedDispatcher.sse(
                "data: {\"choices\":[{\"delta\":{\"content\":\"Здрав\"}}]}\n\n" +
                    "event: shutdown\ndata: {\"reason\":\"server_restart\"}\n\n",
            )
        }

        main.run { controller.send("привет") }

        await(controller) { s ->
            !s.sending && s.messages.any { it.serverId == 8L } && s.messages.none { it.content == "Здрав" }
        }
        val state = controller.state.value
        assertEquals(listOf("привет", "Здравствуйте"), state.messages.map { it.content })
        assertEquals(listOf(7L, 8L), state.messages.map { it.serverId })
    }

    /**
     * Часы устройства спешат больше допуска, тред пуст, отправка оборвана, а сервер сообщение и
     * ответ записал. До правки эхо не узнавалось по времени: «Повторить» на доставленном
     * сообщении, серверная копия рядом и недописанный пузырь — повтор дал бы дубль и второй
     * платный ответ.
     */
    @Test
    fun `обрыв при спешащих часах и пустом треде засчитывается доставкой`() {
        val dispatcher = ScriptedDispatcher().also { server.dispatcher = it }
        val controller = controller()
        main.run { controller.start() }
        await(controller) { it.ready }
        val serverNow = System.currentTimeMillis() - 6 * 60 * 1000L
        dispatcher.historyFallback = {
            ScriptedDispatcher.history(
                messages = """{"id":7,"role":"user","content":"привет","createdAt":"${iso(serverNow)}"},
                   {"id":8,"role":"assistant","content":"Здравствуйте","createdAt":"${iso(serverNow)}"}""",
            )
        }
        dispatcher.streamFallback = { brokenStream(metaFrame) }

        main.run { controller.send("привет") }

        await(controller) { s ->
            !s.sending && s.messages.any { it.serverId == 8L } && s.messages.none { it.content == "нача" }
        }
        val state = controller.state.value
        assertNull(state.retryable)
        assertEquals(listOf("привет", "Здравствуйте"), state.messages.map { it.content })
        assertEquals(listOf(7L, 8L), state.messages.map { it.serverId })
        assertTrue(state.messages.none { it.failed })
    }

    /**
     * Экран закрыли (`stop()`), пока сообщение отправлялось и эха ещё нет. Раньше отмена только
     * убирала пузырь: сообщение оставалось без пометки и без «Повторить». Паритет с iOS.
     */
    @Test
    fun `закрытие экрана во время отправки помечает сообщение недоставленным`() {
        val dispatcher = ScriptedDispatcher().also { server.dispatcher = it }
        val controller = controller()
        main.run { controller.start() }
        await(controller) { it.ready }
        val streamGate = dispatcher.gateNextStream(ScriptedDispatcher.sse(answerStream))
        main.run { controller.send("привет") }
        dispatcher.awaitStream()

        main.run { controller.stop() }

        await(controller) { it.retryable != null }
        val state = controller.state.value
        assertEquals("привет", state.retryable)
        assertEquals(listOf("привет"), state.messages.map { it.content })
        assertTrue(state.messages.single().failed)
        assertNull(state.connectionError)
        assertTrue(!state.sending)
        streamGate.countDown()
    }

    /** Эхо сообщения уже в ленте — оно доставлено: повтор отправил бы его второй раз. */
    @Test
    fun `закрытие экрана после эха сообщения повтор не предлагает`() {
        val dispatcher = ScriptedDispatcher().also { server.dispatcher = it }
        val echoOnly = """{"id":7,"role":"user","content":"привет","createdAt":"${iso()}"}"""
        val historyGate = dispatcher.gateNextHistory(ScriptedDispatcher.history(messages = echoOnly))
        val streamGate = dispatcher.gateNextStream(ScriptedDispatcher.sse(answerStream))
        val controller = controller()
        main.run { controller.start() }
        dispatcher.awaitHistory()
        main.run { controller.send("привет") }
        dispatcher.awaitStream()
        historyGate.countDown()
        await(controller) { it.ready }
        assertEquals(7L, controller.state.value.messages.single { it.role == "user" }.serverId)

        main.run { controller.stop() }

        await(controller) { s -> s.messages.none { it.role == "assistant" } }
        awaitControllerIdle()
        val state = controller.state.value
        assertNull(state.retryable)
        assertEquals(listOf(7L), state.messages.map { it.serverId })
        assertTrue(state.messages.none { it.failed })
        streamGate.countDown()
    }

    /** Смена пользователя по-прежнему уносит и то, что ещё отправляется. */
    @Test
    fun `смена пользователя убирает и неотправленное сообщение`() {
        val dispatcher = ScriptedDispatcher().also { server.dispatcher = it }
        val controller = controller()
        main.run { controller.start() }
        await(controller) { it.ready }
        val streamGate = dispatcher.gateNextStream(ScriptedDispatcher.sse(answerStream))
        main.run { controller.send("мой номер заказа 123") }
        dispatcher.awaitStream()

        main.run { controller.resetForIdentityChange() }

        assertTrue(controller.state.value.messages.isEmpty())
        assertTrue(!controller.state.value.sending)
        streamGate.countDown()
        await(controller) { it.ready }
        assertTrue(controller.state.value.messages.isEmpty())
        // Отмена отправки прежнего пользователя «Повторить» новому не ставит.
        assertNull(controller.state.value.retryable)
    }

    @Test
    fun `heartbeat снимает баннер прошлой ошибки`() {
        val controller = started()
        server.enqueue(sse("event: heartbeat\ndata: {}\n\ndata: [DONE]\n\n"))
        main.run { controller.store.setError(ChatError("network_io", Res.string.meerbot_err_network)) }

        main.run { controller.send("привет") }

        await(controller) { it.connectionError == null && !it.sending }
    }
}

/**
 * Догон ленты — единственный надёжный канал «менеджер ответил → пользователь увидел»: поток
 * живёт только на время ответа бота, а пуш зависит от бэкенда интегратора.
 *
 * Тесты ужимают периоды до миллисекунд: проверять шестисекундный тик ожиданием шести секунд
 * — верный способ получить мигающий набор в релизном скрипте. Паузы наугад не используются:
 * догон последовательный, поэтому приход (N+1)-го запроса истории означает, что N-я страница
 * уже влита.
 */
class ChatControllerCatchUpTest {

    private lateinit var server: MockWebServer
    private val main = TestMainThread()
    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        scope = CoroutineScope(SupervisorJob() + main.dispatcher)
        ChatController.managerPollIntervalMs = 40L
        ChatController.idlePollIntervalMs = 40L
    }

    @After
    fun tearDown() {
        ChatController.managerPollIntervalMs = 6_000L
        ChatController.idlePollIntervalMs = 12_000L
        scope.cancel()
        main.close()
        server.shutdown()
    }

    private fun controller(): ChatController = ChatController(
        client = ApiClient(
            config = MeerBotConfiguration(
                apiKey = "pk_live_mobile",
                baseUrl = server.url("/").toString().trimEnd('/'),
                sdkVersion = "0.2.4-test",
            ),
            visitorUuid = "11111111-1111-1111-1111-111111111111",
            installationId = "and-22222222-2222-2222-2222-222222222222",
        ),
        scope = scope,
    )

    private fun register() = MockResponse().setBody(
        """{"deviceId":"42","jwt":"jwt-1","expiresIn":900,"attestationRequired":false,"identity":{"status":"not_provided"}}"""
    )

    private fun history(mode: String = "ai", messages: String = "", hasMore: Boolean = false) = MockResponse().setBody(
        """{"messages":[$messages],"hasMore":$hasMore,"mode":"$mode"}"""
    )

    private fun managerMessage(id: Int, text: String) =
        """{"id":$id,"role":"assistant","content":"$text","authorKind":"manager","authorName":"Роман","createdAt":"2026-08-25T10:00:00.000Z"}"""

    private fun await(controller: ChatController, timeoutMs: Long = 5_000, check: (ChatState) -> Boolean) =
        awaitState(controller, timeoutMs, check)

    private fun started(mode: String = "human"): ChatController {
        server.enqueue(register())
        server.enqueue(history(mode = mode))
        val controller = controller()
        main.run { controller.start() }
        await(controller) { it.ready }
        return controller
    }

    /** Старт через диспетчер: ответы по пути, приходы запросов считаются. */
    private fun startedScripted(dispatcher: ScriptedDispatcher): ChatController {
        server.dispatcher = dispatcher
        val controller = controller()
        main.run { controller.start() }
        await(controller) { it.ready }
        return controller
    }

    @Test
    fun `ответ менеджера доезжает без единой отправки`() {
        val controller = started()
        server.enqueue(history(mode = "human", messages = managerMessage(9, "я тут")))

        await(controller) { it.messages.any { m -> m.content == "я тут" } }

        assertEquals("manager", controller.state.value.messages.last().author)
    }

    @Test
    fun `догон несёт курсор since, а не тянет ленту целиком`() {
        val controller = started()
        server.enqueue(history(mode = "human", messages = managerMessage(9, "первое")))
        await(controller) { it.messages.isNotEmpty() }
        server.enqueue(history(mode = "human", messages = managerMessage(10, "второе")))
        await(controller) { it.messages.size == 2 }

        server.takeRequest() // register
        server.takeRequest() // стартовая история
        val firstCatchUp = server.takeRequest().requestUrl!!
        val secondCatchUp = server.takeRequest().requestUrl!!

        assertNull(firstCatchUp.queryParameter("since"))
        assertEquals("9", secondCatchUp.queryParameter("since"))
    }

    @Test
    fun `повторная страница не дублирует сообщение`() {
        val dispatcher = ScriptedDispatcher()
        dispatcher.historyFallback = { ScriptedDispatcher.history(mode = "human", messages = managerMessage(9, "я тут")) }
        val controller = startedScripted(dispatcher)
        dispatcher.clearArrivals()

        // Четыре прихода после старта — не меньше трёх влитых повторов той же страницы.
        repeat(4) { dispatcher.awaitHistory() }

        assertEquals(1, controller.state.value.messages.size)
    }

    /** Оборванная сеть у того, кто просто смотрит переписку, — не повод красить экран. */
    @Test
    fun `ошибка фонового догона не показывается пользователю`() {
        val dispatcher = ScriptedDispatcher()
        val controller = startedScripted(dispatcher)
        dispatcher.historyFallback = { ScriptedDispatcher.error(500, "internal") }
        dispatcher.clearArrivals()

        repeat(3) { dispatcher.awaitHistory() }

        assertNull(controller.state.value.connectionError)
    }

    /**
     * Гарантия здесь — «после stop() НОВЫЕ циклы догона не начинаются», а не «сеть замирает в
     * ту же наносекунду»: запрос, отправленный до stop(), долетает. Поэтому сначала все задачи
     * доводятся до конца, и уже тогда проверяется, что живых задач — а значит и новых запросов —
     * нет.
     */
    @Test
    fun `stop прерывает зависшее чтение истории без ожидания сетевого таймаута`() {
        server.enqueue(register())
        server.enqueue(history(mode = "human"))
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val controller = controller()
        main.run { controller.startLatest() }
        await(controller) { it.ready }
        repeat(3) { assertNotNull(server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS)) }
        main.run { controller.stop() }
        awaitIdle(scope)
        assertTrue(scope.coroutineContext.job.children.none { it.isActive })
        assertNull(controller.state.value.connectionError)
    }

    @Test
    fun `stop останавливает догон`() {
        val dispatcher = ScriptedDispatcher()
        dispatcher.historyFallback = { ScriptedDispatcher.history(mode = "human") }
        val controller = startedScripted(dispatcher)
        dispatcher.clearArrivals()
        repeat(2) { dispatcher.awaitHistory() }

        main.run { controller.stop() }
        awaitIdle(scope)
        val afterStop = server.requestCount

        assertTrue(scope.coroutineContext.job.children.none { it.isActive })
        assertEquals(afterStop, server.requestCount)
    }

    /**
     * Сервер не признаёт устройство и после переподключения. Без остановки каждый тик — это
     * рукопожатие и две истории, вечно и молча. Опрос встаёт (в scope не остаётся задач — новых
     * запросов быть не может), экран говорит правду, повторное открытие возвращает догон.
     */
    @Test
    fun `непризнанное после переподключения устройство останавливает фоновый догон`() {
        val dispatcher = ScriptedDispatcher()
        val controller = startedScripted(dispatcher)

        dispatcher.historyFallback = { ScriptedDispatcher.error(401, "device_not_found") }
        await(controller) { it.connectionError?.code == "device_not_found" }
        awaitIdle(scope)

        assertEquals(Res.string.meerbot_err_session_lost, controller.state.value.connectionError?.messageRes)

        dispatcher.historyFallback = { ScriptedDispatcher.history(mode = "human") }
        main.run { controller.start() }
        await(controller) { it.connectionError == null }
        // В момент снятия ошибки активен ещё сам догон. Проверяем опрос после его завершения.
        main.run { assertTrue(scope.coroutineContext.job.children.any { it.isActive }) }
    }

    /** Возврат из фона — не действие пользователя в чате: остановленный догон он не будит. */
    @Test
    fun `возврат из фона не будит остановленный догон`() {
        val dispatcher = ScriptedDispatcher()
        val controller = startedScripted(dispatcher)
        dispatcher.historyFallback = { ScriptedDispatcher.error(401, "device_not_found") }
        await(controller) { it.connectionError?.code == "device_not_found" }
        awaitIdle(scope)
        val afterSuspend = server.requestCount

        main.run { controller.onEnterForeground() }

        assertTrue(scope.coroutineContext.job.children.none { it.isActive })
        assertEquals(afterSuspend, server.requestCount)
    }

    /** Экран закрыт — фоновый возврат приложения не имеет права поднимать опрос. */
    @Test
    fun `возврат из фона при закрытом экране ничего не делает`() {
        val controller = started()
        main.run { controller.stop() }
        awaitIdle(scope)
        val afterStop = server.requestCount

        main.run { controller.onEnterForeground() }

        assertTrue(scope.coroutineContext.job.children.none { it.isActive })
        assertEquals(afterStop, server.requestCount)
    }
}

/**
 * Идемпотентная отправка: `clientMessageId` строки ленты, подтверждение приёма в `meta` и
 * повтор тем же id.
 *
 * Сервер в этих тестах возвращает `clientMessageId` ЭХОМ из тела запроса — тест не подставляет
 * его сам, иначе он проверял бы свою же подстановку, а не то, что клиент отправил id строки.
 * Старый сервер (без полей подтверждения) проверяется отдельно: прежнее правило сверки по
 * тексту обязано остаться в силе.
 */
class ChatControllerClientMessageIdTest {

    private lateinit var server: MockWebServer
    private val main = TestMainThread()
    private lateinit var scope: CoroutineScope
    private lateinit var dispatcher: ScriptedDispatcher

    /** `clientMessageId`, пришедшие на сервер, в порядке отправок: повтор обязан прислать тот же. */
    private val sentIds = CopyOnWriteArrayList<String>()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        dispatcher = ScriptedDispatcher().also { server.dispatcher = it }
        scope = CoroutineScope(SupervisorJob() + main.dispatcher)
    }

    @After
    fun tearDown() {
        scope.cancel()
        main.close()
        server.shutdown()
    }

    private fun apiClient(): ApiClient = ApiClient(
        config = MeerBotConfiguration(
            apiKey = "pk_live_mobile",
            baseUrl = server.url("/").toString().trimEnd('/'),
            sdkVersion = "0.2.9-test",
        ),
        visitorUuid = "11111111-1111-1111-1111-111111111111",
        installationId = "and-22222222-2222-2222-2222-222222222222",
    )

    private fun started(client: ApiClient = apiClient()): ChatController {
        val controller = ChatController(client = client, scope = scope)
        main.run { controller.start() }
        awaitState(controller, 5_000) { it.ready }
        return controller
    }

    private fun await(controller: ChatController, check: (ChatState) -> Boolean) =
        awaitState(controller, 5_000, check)

    /** Отвечать на поток по принятому `clientMessageId` и номеру попытки (начиная с первой). */
    private fun respondToStream(response: (id: String, attempt: Int) -> MockResponse) {
        dispatcher.streamResponder = { request ->
            val id = JSONObject(request.body.readUtf8()).optString("clientMessageId")
            sentIds += id
            response(id, sentIds.size)
        }
    }

    private fun metaAccepted(id: String, serverId: Long = 7L, replayed: Boolean = false) =
        "event: meta\ndata: {\"conversationId\":3,\"mode\":\"ai\",\"clientMessageId\":\"$id\"," +
            "\"userMessageId\":$serverId,\"replayed\":$replayed}\n\n"

    private val answerFrames =
        "data: {\"choices\":[{\"delta\":{\"content\":\"Здравствуйте\"}}]}\n\ndata: [DONE]\n\n"

    /** Оборванный посреди тела поток: значимые кадры — в первой половине, дальше заполнитель. */
    private fun brokenStream(frames: String) = ScriptedDispatcher.sse(
        frames + "data: {\"choices\":[{\"delta\":{\"content\":\"нача\"}}]}\n\n" +
            "event: heartbeat\ndata: {}\n\n".repeat(40),
    ).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)

    /** Строка пользователя в истории: ключ `clientMessageId` есть всегда — сервер его знает. */
    private fun userEcho(serverId: Long, clientId: String?, text: String = "привет") =
        """{"id":$serverId,"role":"user","content":"$text","clientMessageId":${
            clientId?.let { "\"$it\"" } ?: "null"
        },"createdAt":"${iso()}"}"""

    private fun answerRow(serverId: Long, text: String = "Здравствуйте") =
        """{"id":$serverId,"role":"assistant","content":"$text","createdAt":"${iso()}"}"""

    private fun historyOf(vararg rows: String, mode: String = "ai") =
        ScriptedDispatcher.history(mode = mode, messages = rows.joinToString(","))

    @Test
    fun `отправка несёт id строки ленты, подтверждение сажает серверный id`() {
        val controller = started()
        respondToStream { id, _ -> ScriptedDispatcher.sse(metaAccepted(id) + answerFrames) }
        dispatcher.historyFallback = { historyOf(userEcho(7L, sentIds.last()), answerRow(8L)) }

        main.run { controller.send("привет") }

        await(controller) { s -> !s.sending && s.messages.any { it.serverId == 8L } }
        val state = controller.state.value
        val local = state.messages.single { it.role == "user" }
        // Ушёл именно id строки ленты: повтор возьмёт ту же строку и пришлёт тот же id.
        assertEquals(local.id, sentIds.single())
        assertEquals(7L, local.serverId)
        assertEquals(listOf("привет", "Здравствуйте"), state.messages.map { it.content })
        assertTrue(state.messages.none { it.failed })
        assertNull(state.retryable)
    }

    /**
     * Обрыв после подтверждения приёма: сообщение на сервере есть, ответа нет. Пользователь
     * обязан увидеть «Повторить», а повтор — уйти с тем же id: сервер не сохранит сообщение
     * дважды и не оплатит второй ответ модели. Повторный ответ (`replayed`) рисуется один раз.
     */
    @Test
    fun `обрыв после подтверждения приёма даёт повтор тем же id и один ответ`() {
        val controller = started()
        respondToStream { id, attempt ->
            if (attempt == 1) brokenStream(metaAccepted(id))
            else ScriptedDispatcher.sse(metaAccepted(id, replayed = true) + answerFrames)
        }
        dispatcher.historyFallback = { historyOf(userEcho(7L, sentIds.last())) }

        main.run { controller.send("привет") }

        await(controller) { it.retryable != null }
        val interrupted = controller.state.value
        assertEquals("привет", interrupted.retryable)
        val local = interrupted.messages.single { it.role == "user" }
        assertEquals(7L, local.serverId)
        assertTrue(local.failed)

        dispatcher.historyFallback = { historyOf(userEcho(7L, sentIds.last()), answerRow(8L)) }
        main.run { controller.retry() }

        await(controller) { s -> !s.sending && s.messages.any { it.serverId == 8L } }
        val state = controller.state.value
        assertEquals(2, sentIds.size)
        assertEquals(sentIds[0], sentIds[1])
        assertEquals(local.id, state.messages.single { it.role == "user" }.id)
        // Повторный ответ сервера (`replayed`) рисуется ОДИН раз. Обрывок первой попытки
        // («нача») в ленте остаётся — так было и до 0.2.9: полученный текст не выбрасывается.
        assertEquals(listOf("привет", "нача", "Здравствуйте"), state.messages.map { it.content })
        assertEquals(listOf(7L, null, 8L), state.messages.map { it.serverId })
        assertEquals(1, state.messages.count { it.content == "Здравствуйте" })
        assertTrue(state.messages.none { it.failed })
        assertNull(state.retryable)
    }

    /**
     * 409 `generation_in_progress`: ответ на это сообщение уже генерирует другой запрос. Строка
     * узнаётся в истории по id, ответа пока нет — «Повторить» с понятным текстом. Пришедший
     * ответ снимает и пометку, и кнопку сам, без действий пользователя.
     */
    @Test
    fun `ответ ещё готовится — повтор предлагается, а пришедший ответ его снимает`() {
        val api = apiClient()
        val controller = started(api)
        // Диалог открыт прошлым потоком: иначе история после ошибки не запрашивается.
        api.rememberConversationId(3)
        respondToStream { _, _ -> ScriptedDispatcher.error(409, "generation_in_progress") }
        dispatcher.historyFallback = { historyOf(userEcho(7L, sentIds.last())) }

        main.run { controller.send("привет") }

        await(controller) { it.retryable != null }
        val waiting = controller.state.value
        assertEquals("привет", waiting.retryable)
        assertEquals(Res.string.meerbot_err_generation_in_progress, waiting.connectionError?.messageRes)
        val local = waiting.messages.single { it.role == "user" }
        assertEquals(7L, local.serverId)
        assertTrue(local.failed)

        dispatcher.historyFallback = { historyOf(userEcho(7L, sentIds.last()), answerRow(8L)) }
        main.run { controller.refresh() }

        await(controller) { s -> s.retryable == null && s.messages.any { it.serverId == 8L } }
        // Слияние ленты снимает повтор, а баннер сбрасывается в конце того же догона.
        val state = main.run { controller.state.value }
        assertTrue(state.messages.none { it.failed })
        assertNull(state.connectionError)
    }

    /**
     * `event: error` после того, как сервер сообщение сохранил: ответа нет, но отправлять второй
     * раз нечего. «Повторить» безопасен, и баннер обязан вернуться — догон между ошибкой и
     * проверкой его снимает.
     */
    @Test
    fun `ошибка потока после сохранения сообщения оставляет повтор и баннер`() {
        val controller = started()
        respondToStream { id, _ ->
            ScriptedDispatcher.sse(
                metaAccepted(id) + "event: error\ndata: {\"code\":\"ai_unavailable\",\"message\":\"нет ИИ\"}\n\n",
            )
        }
        dispatcher.historyFallback = { historyOf(userEcho(7L, sentIds.last())) }

        // Читаем первое изменение сразу в потоке публикации: обычный подписчик может пропустить
        // промежуточное состояние и получить уже исправленный снимок.
        val firstFailure = scope.async(Dispatchers.Unconfined) {
            controller.state.first { it.retryable != null || it.messages.any { row -> row.failed } }
        }
        main.run { controller.send("привет") }

        await(controller) { it.retryable != null }
        val state = controller.state.value
        assertEquals("привет", state.retryable)
        assertEquals("ai_unavailable", state.connectionError?.code)
        assertEquals(Res.string.meerbot_err_ai_unavailable, state.connectionError?.messageRes)
        assertTrue(state.messages.single { it.role == "user" }.failed)
        assertTrue(!state.sending)

        val first = runBlocking { withTimeout(5_000) { firstFailure.await() } }
        assertEquals("привет", first.retryable)
        assertEquals("ai_unavailable", first.connectionError?.code)
        assertTrue(first.messages.single { it.role == "user" }.failed)
    }

    /** Диалог ведёт человек: ответ придёт от него, и «Повторить» на доставленном не нужен. */
    @Test
    fun `в режиме менеджера подтверждённое сообщение повтора не просит`() {
        val controller = started()
        respondToStream { id, _ ->
            ScriptedDispatcher.sse(
                metaAccepted(id) + "event: error\ndata: {\"code\":\"ai_unavailable\",\"message\":\"нет ИИ\"}\n\n",
            )
        }
        dispatcher.historyFallback = { historyOf(userEcho(7L, sentIds.last()), mode = "human") }

        main.run { controller.send("привет") }

        // Режим приходит из догона ПОСЛЕ потока, и решение о «Повторить» принимается сразу за
        // ним, без ожиданий: дождавшись режима, состояние можно читать.
        await(controller) { s -> !s.sending && s.mode == ChatMode.Human && s.messages.any { it.serverId == 7L } }
        main.run { controller.stop() }
        awaitIdle(scope)
        val state = controller.state.value
        assertEquals(ChatMode.Human, state.mode)
        assertNull(state.retryable)
        assertTrue(state.messages.none { it.failed })
    }

    /**
     * Старый сервер подтверждения не присылает и ключа `clientMessageId` в истории не знает:
     * сверка по тексту остаётся единственным правилом, и поведение 0.2.8 сохраняется.
     */
    @Test
    fun `старый сервер без подтверждения работает по прежнему правилу`() {
        val controller = started()
        respondToStream { _, _ ->
            brokenStream("event: meta\ndata: {\"conversationId\":3,\"mode\":\"ai\"}\n\n")
        }
        dispatcher.historyFallback = {
            ScriptedDispatcher.history(
                messages = """{"id":7,"role":"user","content":"привет","createdAt":"${iso()}"},
                   {"id":8,"role":"assistant","content":"Здравствуйте","createdAt":"${iso()}"}""",
            )
        }

        main.run { controller.send("привет") }

        await(controller) { s -> s.messages.any { it.serverId == 8L } }
        main.run { controller.stop() }
        awaitIdle(scope)
        val state = controller.state.value
        // Эхо узнано по тексту: сообщение доставлено, ответ дописан, дубля нет.
        assertEquals(listOf("привет", "Здравствуйте"), state.messages.map { it.content })
        assertEquals(listOf(7L, 8L), state.messages.map { it.serverId })
        assertTrue(state.messages.none { it.failed })
        assertNull(state.retryable)
        // Id всё равно отправлен: сервер, который его не знает, поле игнорирует.
        assertTrue(sentIds.single().isNotEmpty())
    }

    /**
     * «Повторить» по устаревшему состоянию хоста: закрытый диалог сообщений не принимает, а во
     * время отправки повтор отменил бы её же поток и увёл сообщение в недоставленные.
     */
    @Test
    fun `повтор не уходит в закрытом диалоге и во время отправки`() {
        val controller = started()
        val gate = dispatcher.gateNextStream(ScriptedDispatcher.sse(answerFrames))
        main.run { controller.store.setRetryable("привет") }
        main.run { controller.store.setMode(ChatMode.Closed) }

        main.run { controller.retry() }

        assertEquals(0, dispatcher.streamArrivalCount())
        assertEquals("привет", controller.state.value.retryable)

        main.run { controller.store.setMode(ChatMode.Ai) }
        main.run { controller.store.setSending(true) }
        main.run { controller.retry() }

        assertEquals(0, dispatcher.streamArrivalCount())
        assertEquals("привет", controller.state.value.retryable)
        gate.countDown()
    }

    /**
     * Рукопожатие внутри отправки вернуло ДРУГОЕ устройство (отставная строка восстановлена,
     * либо заведена новая): серверные id глобальны, поэтому курсор прежнего треда пропустил бы
     * строки нового, что старше его. Лента прежнего треда уходит, история читается с нуля.
     */
    @Test
    fun `другое устройство после рукопожатия перечитывает ленту с нуля`() {
        dispatcher.historyFallback = {
            ScriptedDispatcher.history(
                messages = """{"id":90,"role":"assistant","content":"прежний тред","createdAt":"2026-08-14T10:00:00.000Z"}""",
            )
        }
        val controller = started()
        assertEquals(90L, controller.state.value.lastServerMessageId)

        // Токен устарел посреди отправки: клиент переподключается, и сервер отдаёт другое устройство.
        dispatcher.registerFallback = {
            MockResponse().setBody(
                """{"deviceId":"43","jwt":"jwt-2","expiresIn":900,"attestationRequired":false,"identity":{"status":"not_provided"}}""",
            )
        }
        respondToStream { id, attempt ->
            if (attempt == 1) ScriptedDispatcher.error(401, "jwt_expired")
            else ScriptedDispatcher.sse(metaAccepted(id, serverId = 101L) + answerFrames)
        }
        dispatcher.clearArrivals()
        dispatcher.historyFallback = { historyOf(userEcho(101L, sentIds.last()), answerRow(102L)) }

        main.run { controller.send("привет") }

        await(controller) { s -> !s.sending && s.messages.any { it.serverId == 102L } }
        val state = controller.state.value
        // Строки прежнего треда ушли вместе с курсором; своя отправка осталась.
        assertEquals(listOf("привет", "Здравствуйте"), state.messages.map { it.content })
        assertEquals(listOf(101L, 102L), state.messages.map { it.serverId })
        assertEquals(102L, state.lastServerMessageId)
        // История после смены устройства запрашивается без курсора прежнего треда.
        val paths = generateSequence { if (dispatcher.historyArrivalCount() > 0) dispatcher.awaitHistory().path else null }
        assertTrue(paths.none { it.contains("since") })
    }
}
