package ru.meerbot.sdk.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import ru.meerbot.sdk.resources.*
import ru.meerbot.sdk.state.ChatMode
import ru.meerbot.sdk.state.MessageButton
import ru.meerbot.sdk.testing.ScriptedDispatcher
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Сетевой слой канала `mobile_app` против MockWebServer.
 *
 * Проверяем форму запросов (её ломали дважды — сперва полем `content`, потом чужим каналом),
 * поведение с токеном и поведение при обрыве: то, чего не видно глазами в приложении.
 */
class ApiClientTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `регистрация даёт вопросы история даёт диалог ответы не смешивают два типа ссылок`() = runBlocking {
        server.enqueue(MockResponse().setBody(
            """{"deviceId":"42","jwt":"jwt","expiresIn":900,"chat":{"quickReplies":[{"id":"a","text":"Вопрос"}]}}"""
        ))
        server.enqueue(MockResponse().setBody("""{"messages":[],"conversationId":54}"""))
        repeat(2) { server.enqueue(sse("data: [DONE]\n\n")) }
        val api = client()
        api.history()
        assertEquals(54L, api.conversationIds.value)
        assertEquals("Вопрос", api.quickReplies.value.single().text)
        server.takeRequest()
        server.takeRequest()
        api.sendMessage("Вопрос", null, emptyList(), ApiClient.ChatTap("a")).toList()
        val question = JSONObject(server.takeRequest().body.readUtf8())
        assertEquals("a", question.getString("quickReplyId"))
        assertFalse(question.has("button"))
        api.sendMessage("Да", null, emptyList(), ApiClient.ChatTap("2", 123)).toList()
        val reply = JSONObject(server.takeRequest().body.readUtf8())
        assertFalse(reply.has("quickReplyId"))
        assertEquals(123, reply.getJSONObject("button").getInt("messageId"))
        assertEquals("2", reply.getJSONObject("button").getString("buttonId"))
    }

    /** Число — знак; `null`, отсутствие поля и мусор — «прочтение неизвестно», лента при этом цела. */
    @Test
    fun `водяной знак прочтения поддержкой разбирается без падений`() = runBlocking {
        server.enqueue(registerResponse())
        val values = listOf("7", "null", null, "\"7\"", "true", "0", "-3", "7.9", "2147483648")
        values.forEach { value ->
            val field = value?.let { ""","supportReadThroughId":$it""" } ?: ""
            server.enqueue(MockResponse().setBody(
                """{"messages":[{"id":5,"role":"user","content":"привет"}],"hasMore":false,"mode":"human"$field}"""
            ))
        }
        val api = client()
        val parsed = values.map {
            val page = api.history(since = 1)
            assertEquals("мусор в знаке не роняет ленту", listOf(5L), page.messages.map { m -> m.id })
            page.supportReadThroughId
        }
        assertEquals(listOf<Long?>(7L, null, null, null, null, null, null, null, null), parsed)
    }

    @Test
    fun `клик принимает 204 а оценка при конфликте берётся с сервера`() = runBlocking {
        server.enqueue(registerResponse())
        server.enqueue(MockResponse().setResponseCode(204))
        server.enqueue(MockResponse().setResponseCode(409).setBody("""{"error":{"code":"already_rated"},"value":1}"""))
        server.enqueue(MockResponse().setBody("""{"value":4}"""))
        val api = client()
        assertNull(api.action(24, "img", attachment = true))
        server.takeRequest()
        val banner = server.takeRequest()
        assertEquals("/api/v1/mobile/actions", banner.path)
        assertEquals("Bearer jwt-1", banner.getHeader("Authorization"))
        val body = JSONObject(banner.body.readUtf8())
        assertEquals("img", body.getString("attachmentId"))
        assertFalse(body.has("buttonId"))
        assertEquals(1, api.action(24, "0", score = 5))
        val rating = JSONObject(server.takeRequest().body.readUtf8())
        assertEquals("rating", rating.getString("type"))
        assertEquals(5, rating.getInt("value"))
        assertEquals(4, api.action(25, "1", score = 4))
    }

    @Test
    fun `привязка без чата подтверждает только текущий токен`() = runBlocking {
        val api = client()
        server.enqueue(registerResponse(identityStatus = "verified"))
        api.setIdentityToken("token")
        assertEquals(IdentityStatus.Verified, api.registeredIdentity("token"))
        val mismatch = runCatching { api.registeredIdentity("old") }.exceptionOrNull()
        assertEquals(MeerBotError.Cancelled, mismatch)
        assertEquals(1, server.requestCount)
    }

    private fun client(
        logoutFlag: LogoutFlagStore = InMemoryLogoutFlagStore(),
        seq: IdentitySeqStore = InMemoryIdentitySeqStore(),
    ) = ApiClient(
        config = MeerBotConfiguration(
            apiKey = "pk_live_mobile",
            baseUrl = server.url("/").toString().trimEnd('/'),
            sdkVersion = "0.2.0-test",
        ),
        visitorUuid = VISITOR,
        installationId = INSTALLATION,
        httpClient = ApiClient.defaultHttpClient(),
        logoutFlag = logoutFlag,
        identitySeq = seq,
    )

    /** Сервер с воротами: ответ рукопожатия уходит только по сигналу теста. */
    private fun gated(): ScriptedDispatcher = ScriptedDispatcher().also { server.dispatcher = it }

    /** `unlinked = null` — ответ старого сервера, который поля не знает. */
    private fun registerResponse(
        jwt: String = "jwt-1",
        expiresIn: Int = 900,
        identityStatus: String = "not_provided",
        attestationRequired: Boolean = false,
        unlinked: Boolean? = null,
    ) = MockResponse().setBody(
        JSONObject()
            .put("deviceId", "42")
            .put("jwt", jwt)
            .put("expiresIn", expiresIn)
            .put("attestationRequired", attestationRequired)
            .put(
                "identity",
                JSONObject().put("status", identityStatus)
                    .apply { if (unlinked != null) put("unlinked", unlinked) },
            )
            .toString()
    )

    private fun registerBody() = JSONObject(server.takeRequest().body.readUtf8())

    private fun sse(body: String) = MockResponse()
        .setHeader("Content-Type", "text/event-stream")
        .setBody(body)

    /** Отказы канала приходят без поля `type`, в отличие от веб-виджета. */
    private fun errorResponse(status: Int, code: String) = MockResponse()
        .setResponseCode(status)
        .setBody("""{"error":{"code":"$code","message":"nope"}}""")

    // ─── Рукопожатие ──────────────────────────────────────────────────────────────────────

    @Test
    fun `рукопожатие идёт в канал приложения, а не в виджет`() = runBlocking {
        server.enqueue(registerResponse())

        val session = client().openSession()

        val request = server.takeRequest()
        assertEquals("/api/v1/mobile/register", request.path)
        val body = JSONObject(request.body.readUtf8())
        assertEquals("pk_live_mobile", body.getString("key"))
        assertEquals(expectedPlatformName, body.getString("platform"))
        assertEquals(VISITOR, body.getString("visitorUuid"))
        assertEquals(INSTALLATION, body.getString("deviceToken"))
        assertEquals("0.2.0-test", request.getHeader("X-SDK-Version"))
        // Origin у нативного приложения нет: выдумывать его, как делал виджетный клиент,
        // больше не нужно.
        assertNull(request.getHeader("Origin"))

        assertEquals("42", session.deviceId)
        assertEquals(IdentityStatus.NotProvided, session.identityStatus)
    }

    @Test
    fun `без сборщика device-контекста поле device в рукопожатие не попадает`() = runBlocking {
        // `client()` (как и большинство тестов файла) собирает ApiClient с платформой по
        // умолчанию — без device-контекста (Android: без appContext, как до 0.3.0). Пустого/null
        // `device` в теле быть не должно.
        server.enqueue(registerResponse())

        client().openSession()

        val body = JSONObject(server.takeRequest().body.readUtf8())
        assertFalse(body.has("device"))
    }

    @Test
    fun `токен идентичности уходит в рукопожатие и статус возвращается`() = runBlocking {
        server.enqueue(registerResponse(identityStatus = "verified"))
        val api = client()

        api.setIdentityToken("signed.jwt.here")
        val session = api.openSession()

        val body = JSONObject(server.takeRequest().body.readUtf8())
        assertEquals("signed.jwt.here", body.getString("identityToken"))
        assertEquals(IdentityStatus.Verified, session.identityStatus)
        assertEquals(IdentityStatus.Verified, api.identityStatus)
    }

    @Test
    fun `отклонённая идентичность не роняет сессию`() = runBlocking {
        // Сервер отвечает 200 и анонимной сессией: чат обязан работать, даже если у
        // интегратора протух секрет. Клиент должен уметь это показать, а не молчать.
        server.enqueue(registerResponse(identityStatus = "rejected"))
        val api = client()

        api.setIdentityToken("bad")
        api.openSession()

        assertEquals(IdentityStatus.Rejected, api.identityStatus)
    }

    @Test
    fun `смена токена идентичности сбрасывает текущую сессию`() = runBlocking {
        server.enqueue(registerResponse(jwt = "jwt-anon"))
        server.enqueue(registerResponse(jwt = "jwt-identified", identityStatus = "verified"))
        val api = client()

        assertEquals("jwt-anon", api.validToken())
        api.setIdentityToken("signed")
        // Ждать 15 минут до применения identity нельзя — токен обязан обновиться сразу.
        assertEquals("jwt-identified", api.validToken())
        assertEquals(2, server.requestCount)
    }

    // ─── Выход ────────────────────────────────────────────────────────────────────────────

    @Test
    fun `без выхода поле logout в рукопожатие не уходит`() = runBlocking {
        // Сервер держит связь устройства, пока не придёт явный выход: лишний `logout` отвязал
        // бы вошедшего пользователя на каждом старте.
        server.enqueue(registerResponse())

        client().openSession()

        assertFalse(registerBody().has("logout"))
    }

    @Test
    fun `выход уходит в рукопожатие без токена идентичности`() = runBlocking {
        server.enqueue(registerResponse(identityStatus = "verified"))
        server.enqueue(registerResponse(unlinked = true))
        val api = client()
        api.setIdentityToken("signed")
        api.openSession()

        api.logout()
        api.openSession()

        assertEquals("signed", registerBody().getString("identityToken"))
        val body = registerBody()
        assertTrue(body.getBoolean("logout"))
        assertFalse(body.has("identityToken"))
    }

    @Test
    fun `подтверждённый сервером выход больше не повторяется`() = runBlocking {
        val flag = InMemoryLogoutFlagStore()
        server.enqueue(registerResponse(unlinked = true))
        server.enqueue(registerResponse(jwt = "jwt-2"))
        val api = client(flag)

        api.logout()
        api.openSession()
        assertFalse(flag.pending)
        api.invalidateToken()
        api.openSession()

        assertTrue(registerBody().getBoolean("logout"))
        assertFalse(registerBody().has("logout"))
    }

    @Test
    fun `unlinked false тоже подтверждает выход`() = runBlocking {
        // Устройство без связи: отвязывать нечего, но сервер выход понял — слать снова незачем.
        val flag = InMemoryLogoutFlagStore()
        server.enqueue(registerResponse(unlinked = false))
        val api = client(flag)

        api.logout()
        api.openSession()

        assertFalse(flag.pending)
    }

    @Test
    fun `старый сервер без unlinked получает выход снова`() = runBlocking {
        val flag = InMemoryLogoutFlagStore()
        server.enqueue(registerResponse())
        server.enqueue(registerResponse(jwt = "jwt-2"))
        val api = client(flag)

        api.logout()
        api.openSession()
        assertTrue(flag.pending)
        api.invalidateToken()
        api.openSession()

        assertTrue(registerBody().getBoolean("logout"))
        assertTrue(registerBody().getBoolean("logout"))
    }

    @Test
    fun `выход из прошлого запуска уходит в первое рукопожатие`() = runBlocking {
        // Флаг лежит в хранилище, а клиент создан заново — как после перезапуска процесса.
        server.enqueue(registerResponse(unlinked = true))
        val flag = InMemoryLogoutFlagStore(pending = true)

        client(flag).openSession()

        assertTrue(registerBody().getBoolean("logout"))
        assertFalse(flag.pending)
    }

    @Test
    fun `выход сбрасывает сессию сразу`() = runBlocking {
        server.enqueue(registerResponse(jwt = "jwt-linked", identityStatus = "verified"))
        server.enqueue(registerResponse(jwt = "jwt-anon", unlinked = true))
        val api = client()
        api.setIdentityToken("signed")
        assertEquals("jwt-linked", api.validToken())
        api.rememberConversationId(77)

        api.logout()

        assertNull(api.conversationId)
        assertEquals(IdentityStatus.NotProvided, api.identityStatus)
        assertEquals("jwt-anon", api.validToken())
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `выход и новый токен уходят одним рукопожатием`() = runBlocking {
        // Сервер решает сам: другой пользователь — новая строка, тот же — связь остаётся.
        server.enqueue(registerResponse(identityStatus = "verified", unlinked = true))
        val api = client()

        api.logout()
        api.setIdentityToken("B")
        api.openSession()

        val body = registerBody()
        assertTrue(body.getBoolean("logout"))
        assertEquals("B", body.getString("identityToken"))
    }

    /**
     * Рукопожатие ушло до выхода, ответ пришёл после. Его JWT выписан на устройство прежнего
     * пользователя: сохранить его — значит открыть следующему человеку чужую ленту.
     */
    @Test
    fun `рукопожатие, начатое до выхода, своей сессии не сохраняет`() = runBlocking {
        val flag = InMemoryLogoutFlagStore()
        val dispatcher = gated()
        val gate = dispatcher.gateNextRegister(registerResponse(jwt = "jwt-linked", identityStatus = "verified"))
        dispatcher.registerFallback = { registerResponse(jwt = "jwt-anon", unlinked = true) }
        val api = client(flag)
        api.setIdentityToken("signed")

        val token = withContext(Dispatchers.Default) {
            val pending = async { api.validToken() }
            assertEquals("signed", JSONObject(dispatcher.awaitRegister().body.readUtf8()).getString("identityToken"))
            api.logout()
            gate.countDown()
            pending.await()
        }

        assertEquals("jwt-anon", token)
        val retry = JSONObject(dispatcher.awaitRegister().body.readUtf8())
        assertTrue(retry.getBoolean("logout"))
        assertFalse(retry.has("identityToken"))
        assertFalse(flag.pending)
        assertEquals("jwt-anon", api.validToken())
        assertEquals(2, server.requestCount)
    }

    /**
     * Ответ прежнему пользователю чужой, даже битый: его ошибка показала бы новому человеку
     * провал запроса, которого тот не делал. Поколение сверяется до разбора тела.
     */
    @Test
    fun `битый ответ прежнему пользователю уходит в повтор, а не в ошибку`() = runBlocking {
        val dispatcher = gated()
        val gate = dispatcher.gateNextRegister(MockResponse().setBody("<html>gateway</html>"))
        dispatcher.registerFallback = { registerResponse(jwt = "jwt-B") }
        val api = client()

        val token = withContext(Dispatchers.Default) {
            val pending = async { api.validToken() }
            dispatcher.awaitRegister()
            api.setIdentityToken("B")
            gate.countDown()
            pending.await()
        }

        assertEquals("jwt-B", token)
        assertEquals("B", JSONObject(dispatcher.awaitRegister().body.readUtf8()).getString("identityToken"))
    }

    @Test
    fun `две смены пользователя в полёте исчерпывают обе попытки`() = runBlocking {
        val dispatcher = gated()
        val first = dispatcher.gateNextRegister()
        val second = dispatcher.gateNextRegister()
        val api = client()

        val error = withContext(Dispatchers.Default) {
            val pending = async { runCatching { api.validToken() }.exceptionOrNull() }
            dispatcher.awaitRegister()
            api.setIdentityToken("B")
            first.countDown()
            dispatcher.awaitRegister()
            api.setIdentityToken("C")
            second.countDown()
            pending.await()
        }

        assertEquals(MeerBotError.Cancelled, error)
        assertEquals(2, server.requestCount)
    }

    /**
     * Хост выпускает токен на каждый вход в чат. Ответ со старым токеном того же человека не
     * чужой: его JWT отдаётся ждущему запросу, но не кэшируется. Повтора нет — он съедал бы
     * попытку и делал лишний `/register`; свежий токен уходит со следующим рукопожатием.
     */
    @Test
    fun `свежий токен того же пользователя в полёте не повторяет рукопожатие и не кэширует ответ`() = runBlocking {
        val dispatcher = gated()
        val first = dispatcher.gateNextRegister(registerResponse(jwt = "jwt-1", identityStatus = "rejected"))
        dispatcher.registerFallback = { registerResponse(jwt = "jwt-2", identityStatus = "verified") }
        val api = client()
        api.setIdentityToken("A1")

        val token = withContext(Dispatchers.Default) {
            val pending = async { api.validToken() }
            dispatcher.awaitRegister()
            api.refreshIdentityToken("A2")
            first.countDown()
            pending.await()
        }

        assertEquals("jwt-1", token)
        assertEquals(1, server.requestCount)
        // Статус прежнего токена не публикуется: хост уже передал свежий.
        assertEquals(IdentityStatus.NotProvided, api.identityStatus)

        assertEquals("jwt-2", api.validToken())
        assertEquals(IdentityStatus.from("verified"), api.identityStatus)
        assertEquals("A2", JSONObject(dispatcher.awaitRegister().body.readUtf8()).getString("identityToken"))
        assertEquals(2, server.requestCount)
    }

    /**
     * `identify(null)` записал выход на диск, пока летело рукопожатие с прежним выходом. Ответ
     * на прежний не имеет права снять новый: главный поток его ещё не применил, и убитый в этом
     * окне процесс забыл бы выход.
     */
    @Test
    fun `выход, записанный в полёте, не снимается ответом на прежний`() = runBlocking {
        val flag = InMemoryLogoutFlagStore()
        val dispatcher = gated()
        val gate = dispatcher.gateNextRegister(registerResponse(unlinked = true))
        val api = client(flag)
        api.logout()

        withContext(Dispatchers.Default) {
            val pending = async { api.openSession() }
            assertTrue(JSONObject(dispatcher.awaitRegister().body.readUtf8()).getBoolean("logout"))
            api.persistLogoutIntent()
            gate.countDown()
            pending.await()
        }

        assertTrue(flag.pending)
    }

    @Test
    fun `новый токен сбрасывает диалог, курсор и статус прежней identity`() = runBlocking {
        server.enqueue(registerResponse(identityStatus = "verified"))
        val api = client()
        api.setIdentityToken("A")
        api.openSession()
        api.rememberConversationId(77)
        assertTrue(api.identityStatus != IdentityStatus.NotProvided)

        api.setIdentityToken("B")

        assertNull(api.conversationId)
        assertNull(api.lastMessageId)
        assertEquals(IdentityStatus.NotProvided, api.identityStatus)
    }

    /** Поток прежнего человека дописал `meta` уже после смены: диалог новому не достаётся. */
    @Test
    fun `поздний meta потока прежней identity не пишет диалог`() = runBlocking {
        val dispatcher = gated()
        val streamGate = dispatcher.gateNextStream(
            sse("event: meta\ndata: {\"conversationId\":3,\"mode\":\"ai\"}\n\ndata: [DONE]\n\n"),
        )
        val api = client()

        val events = withContext(Dispatchers.Default) {
            val pending = async { api.sendMessage("привет").toList() }
            dispatcher.awaitStream()
            api.setIdentityToken("B")
            streamGate.countDown()
            pending.await()
        }

        assertTrue(events.any { it is ChatStreamEvent.Meta })
        assertNull(api.conversationId)
    }

    @Test
    fun `страница истории прежней identity не двигает курсор`() = runBlocking {
        val dispatcher = gated()
        val gate = dispatcher.gateNextHistory(
            ScriptedDispatcher.history(
                messages = """{"id":9,"role":"assistant","content":"x","createdAt":"2026-08-14T10:00:00.000Z"}""",
            ),
        )
        val api = client()

        withContext(Dispatchers.Default) {
            val pending = async { api.history() }
            dispatcher.awaitHistory()
            api.setIdentityToken("B")
            gate.countDown()
            pending.await()
        }

        assertNull(api.lastMessageId)
    }

    @Test
    fun `смена пользователя без выхода уходит выходом и новым токеном`() = runBlocking {
        server.enqueue(registerResponse(identityStatus = "verified"))
        server.enqueue(registerResponse(identityStatus = "rejected", unlinked = true))
        val flag = InMemoryLogoutFlagStore()
        val api = client(flag)
        api.setIdentityToken("A")
        api.openSession()
        api.rememberConversationId(77)

        api.switchIdentity("B")

        assertTrue(flag.pending)
        assertNull(api.conversationId)
        assertNull(api.lastMessageId)
        assertEquals(IdentityStatus.NotProvided, api.identityStatus)
        api.openSession()
        assertEquals("A", registerBody().getString("identityToken"))
        val body = registerBody()
        assertTrue(body.getBoolean("logout"))
        assertEquals("B", body.getString("identityToken"))
        assertFalse(flag.pending)
    }

    // ─── Публичный setIdentityToken: флаг выхода, как у identify (паритет с iOS) ─────────────

    @Test
    fun `setIdentityToken с другим sub ставит флаг выхода`() = runBlocking {
        server.enqueue(registerResponse(identityStatus = "verified", unlinked = true))
        server.enqueue(registerResponse(jwt = "jwt-2", identityStatus = "rejected", unlinked = true))
        val flag = InMemoryLogoutFlagStore()
        val api = client(flag)
        val tokenB = Jwt.withSub("user-B")

        api.setIdentityToken(Jwt.withSub("user-A"))
        // Первый токен экземпляра: кто был связан с устройством до него, неизвестно.
        assertTrue(flag.pending)
        api.openSession()
        assertFalse(flag.pending)
        api.rememberConversationId(77)

        api.setIdentityToken(tokenB)

        assertTrue(flag.pending)
        assertNull(api.conversationId)
        assertEquals(IdentityStatus.NotProvided, api.identityStatus)
        api.openSession()
        assertTrue(registerBody().getBoolean("logout"))
        val body = registerBody()
        assertTrue(body.getBoolean("logout"))
        assertEquals(tokenB, body.getString("identityToken"))
        assertFalse(flag.pending)
    }

    @Test
    fun `setIdentityToken со свежим токеном того же sub выход не ставит и диалог не сбрасывает`() = runBlocking {
        server.enqueue(registerResponse(identityStatus = "verified", unlinked = true))
        server.enqueue(registerResponse(jwt = "jwt-2", identityStatus = "verified"))
        val flag = InMemoryLogoutFlagStore()
        val api = client(flag)
        api.setIdentityToken(Jwt.withSub("user-A", iat = 1))
        api.validToken()
        assertFalse(flag.pending)
        api.rememberConversationId(77)
        val fresh = Jwt.withSub("user-A", iat = 2)

        api.setIdentityToken(fresh)

        assertFalse(flag.pending)
        assertEquals(77L, api.conversationId)
        assertEquals("jwt-2", api.validToken())
        registerBody()
        val body = registerBody()
        assertFalse(body.has("logout"))
        assertEquals(fresh, body.getString("identityToken"))
    }

    /** Нечитаемый `sub` — не «тот же человек», даже если строка токена та же (как identify). */
    @Test
    fun `setIdentityToken с нечитаемым sub ставит флаг выхода`() = runBlocking {
        server.enqueue(registerResponse(unlinked = true))
        val flag = InMemoryLogoutFlagStore()
        val api = client(flag)
        api.setIdentityToken("opaque")
        api.openSession()
        assertFalse(flag.pending)

        api.setIdentityToken("opaque")

        assertTrue(flag.pending)
    }

    @Test
    fun `setIdentityToken null сбрасывает диалог, но выход не ставит`() = runBlocking {
        server.enqueue(registerResponse(identityStatus = "verified", unlinked = true))
        val flag = InMemoryLogoutFlagStore()
        val api = client(flag)
        api.setIdentityToken(Jwt.withSub("user-A"))
        api.openSession()
        api.rememberConversationId(77)

        api.setIdentityToken(null)

        assertFalse(flag.pending)
        assertNull(api.conversationId)
        assertEquals(IdentityStatus.NotProvided, api.identityStatus)
    }

    /** Клиент хоста из публичного конструктора: флаг в памяти, но в рукопожатие он уходит. */
    @Test
    fun `клиент из публичного конструктора шлёт выход после смены токена`() = runBlocking {
        server.enqueue(registerResponse(unlinked = true))
        val api = ApiClient(
            MeerBotConfiguration(
                apiKey = "pk_live_mobile",
                baseUrl = server.url("/").toString().trimEnd('/'),
                sdkVersion = "0.2.0-test",
            ),
            VISITOR,
            INSTALLATION,
        )

        api.setIdentityToken(Jwt.withSub("user-A"))
        api.openSession()

        assertTrue(registerBody().getBoolean("logout"))
    }

    @Test
    fun `свежий токен того же пользователя выход не шлёт и диалог не сбрасывает`() = runBlocking {
        // `unlinked` снимает флаг, поставленный первым токеном экземпляра.
        server.enqueue(registerResponse(identityStatus = "verified", unlinked = true))
        server.enqueue(registerResponse(jwt = "jwt-2", identityStatus = "verified"))
        val flag = InMemoryLogoutFlagStore()
        val api = client(flag)
        api.setIdentityToken("A1")
        api.validToken()
        api.rememberConversationId(77)

        api.refreshIdentityToken("A2")

        assertEquals("jwt-2", api.validToken())
        registerBody()
        val body = registerBody()
        assertFalse(body.has("logout"))
        assertEquals("A2", body.getString("identityToken"))
        assertFalse(flag.pending)
        assertEquals(77L, api.conversationId)
    }

    @Test
    fun `unlinked не булевым значением выход не подтверждает`() = runBlocking {
        val flag = InMemoryLogoutFlagStore()
        server.enqueue(
            MockResponse().setBody("""{"deviceId":"42","jwt":"j1","expiresIn":900,"identity":{"status":"not_provided","unlinked":"true"}}"""),
        )
        server.enqueue(
            MockResponse().setBody("""{"deviceId":"42","jwt":"j2","expiresIn":900,"identity":{"status":"not_provided","unlinked":null}}"""),
        )
        val api = client(flag)
        api.logout()

        api.openSession()
        assertTrue(flag.pending)
        api.invalidateToken()
        api.openSession()

        assertTrue(flag.pending)
    }

    @Test
    fun `снятое с регистрации устройство переподключается и запрос повторяется один раз`() = runBlocking {
        // После выхода токен прежней сессии указывает на устройство в отставке.
        server.enqueue(registerResponse(jwt = "jwt-old"))
        server.enqueue(errorResponse(401, "device_not_found"))
        server.enqueue(registerResponse(jwt = "jwt-new"))
        server.enqueue(MockResponse().setBody("""{"messages":[],"hasMore":false,"mode":"ai"}"""))

        client().history()

        assertEquals(4, server.requestCount)
        server.takeRequest()
        assertEquals("Bearer jwt-old", server.takeRequest().getHeader("Authorization"))
        server.takeRequest()
        assertEquals("Bearer jwt-new", server.takeRequest().getHeader("Authorization"))
    }

    @Test
    fun `токен без устройства тоже лечится новым рукопожатием`() {
        assertTrue(ApiClient.decodeError(401, """{"error":{"code":"device_claim_missing"}}""").isExpiredToken)
        assertTrue(ApiClient.decodeError(401, """{"error":{"code":"device_not_found"}}""").isExpiredToken)
        assertFalse(ApiClient.decodeError(403, """{"error":{"code":"channel_mismatch"}}""").isExpiredToken)
        // До экрана она доходит, только когда переподключение уже не помогло.
        assertEquals(
            Res.string.meerbot_err_session_lost,
            ApiClient.decodeError(401, """{"error":{"code":"device_not_found"}}""").messageRes,
        )
    }

    @Test
    fun `ошибка ключа отдаёт машинный код`() = runBlocking {
        server.enqueue(errorResponse(401, "key_invalid"))

        val error = runCatching { client().openSession() }.exceptionOrNull()

        assertTrue(error is MeerBotError.Http)
        assertEquals("key_invalid", (error as MeerBotError).code)
        assertEquals(Res.string.meerbot_err_key_invalid, error.messageRes)
    }

    @Test
    fun `действующий токен переиспользуется`() = runBlocking {
        server.enqueue(registerResponse())
        val api = client()

        assertEquals("jwt-1", api.validToken())
        assertEquals("jwt-1", api.validToken())

        assertEquals(1, server.requestCount)
    }

    @Test
    fun `параллельные запросы делают одно рукопожатие`() = runBlocking {
        server.enqueue(registerResponse())
        val api = client()

        val tokens = withContext(Dispatchers.Default) {
            (1..8).map { async { api.validToken() } }.awaitAll()
        }

        assertEquals(List(8) { "jwt-1" }, tokens)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `истекающий токен обновляется`() = runBlocking {
        // expiresIn меньше минуты — переиспользовать такой токен нельзя, он умрёт в полёте.
        server.enqueue(registerResponse(jwt = "jwt-short", expiresIn = 30))
        server.enqueue(registerResponse(jwt = "jwt-fresh"))
        val api = client()

        assertEquals("jwt-short", api.openSession().jwt)
        assertEquals("jwt-fresh", api.validToken())
        assertEquals(2, server.requestCount)
    }

    // ─── Чат ──────────────────────────────────────────────────────────────────────────────

    @Test
    fun `чат идёт по своему роуту и не выбирает диалог`() = runBlocking {
        server.enqueue(registerResponse())
        server.enqueue(sse("event: meta\ndata: {\"conversationId\":77,\"mode\":\"ai\"}\n\ndata: [DONE]\n\n"))
        val api = client()

        api.sendMessage("привет").toList()

        server.takeRequest() // рукопожатие
        val request = server.takeRequest()
        assertEquals("/api/v1/mobile/chat/stream", request.path)
        val body = JSONObject(request.body.readUtf8())
        assertEquals("привет", body.getString("message"))
        // Диалог резолвит сервер по устройству из токена: id в теле означал бы, что клиент
        // выбирает, в чей тред писать.
        assertTrue(!body.has("conversationId"))
        assertEquals("Bearer jwt-1", request.getHeader("Authorization"))
        assertEquals("text/event-stream", request.getHeader("Accept"))
        // Значение из meta наружу отдаём — хосту нужно гасить свой пуш об открытом диалоге.
        assertEquals(77L, api.conversationId)
    }

    @Test
    fun `ответ собирается из множества чанков`() = runBlocking {
        server.enqueue(registerResponse())
        server.enqueue(
            sse(
                buildString {
                    append("event: meta\ndata: {\"conversationId\":1,\"mode\":\"ai\"}\n\n")
                    listOf("Здрав", "ствуй", "те!").forEach {
                        append("data: {\"choices\":[{\"delta\":{\"content\":\"$it\"}}]}\n\n")
                    }
                    append("data: [DONE]\n\n")
                }
            )
        )

        val events = client().sendMessage("привет").toList()

        val text = events.filterIsInstance<ChatStreamEvent.ContentDelta>()
            .joinToString("") { it.text }
        assertEquals("Здравствуйте!", text)
        assertTrue(events.last() is ChatStreamEvent.Done)
    }

    @Test
    fun `протухший токен обновляется и запрос повторяется один раз`() = runBlocking {
        server.enqueue(registerResponse(jwt = "jwt-old"))
        server.enqueue(errorResponse(401, "jwt_expired"))
        server.enqueue(registerResponse(jwt = "jwt-new"))
        server.enqueue(sse("data: {\"choices\":[{\"delta\":{\"content\":\"ок\"}}]}\n\ndata: [DONE]\n\n"))

        val events = client().sendMessage("привет").toList()

        assertTrue(events.any { it is ChatStreamEvent.ContentDelta })
        assertEquals(4, server.requestCount)
        server.takeRequest()
        server.takeRequest()
        server.takeRequest()
        assertEquals("Bearer jwt-new", server.takeRequest().getHeader("Authorization"))
    }

    @Test
    fun `повтор не зацикливается`() = runBlocking {
        server.enqueue(registerResponse(jwt = "jwt-old"))
        server.enqueue(errorResponse(401, "jwt_expired"))
        server.enqueue(registerResponse(jwt = "jwt-new"))
        server.enqueue(errorResponse(401, "jwt_expired"))

        val error = runCatching { client().sendMessage("привет").toList() }.exceptionOrNull()

        assertTrue(error is MeerBotError.Http)
        assertEquals(4, server.requestCount)
    }

    @Test
    fun `чужой канал не лечится повтором`() = runBlocking {
        // 403 channel_mismatch = в конфигурации ключ другого канала. Новый токен будет ровно
        // таким же, поэтому повтор запрещён — и сервер поэтому отдаёт 403, а не 401.
        server.enqueue(registerResponse())
        server.enqueue(errorResponse(403, "channel_mismatch"))

        val error = runCatching { client().sendMessage("привет").toList() }.exceptionOrNull()

        assertEquals("channel_mismatch", (error as MeerBotError).code)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `отказ допуска не выглядит для пользователя как поломка сети`() = runBlocking {
        // Кончился дневной бюджет владельца — 402. Пользователю про чужие деньги знать
        // незачем, но код отказа обязан остаться машинным.
        server.enqueue(registerResponse())
        server.enqueue(errorResponse(402, "daily_budget_exceeded"))

        val error = runCatching { client().sendMessage("привет").toList() }.exceptionOrNull()

        assertEquals("daily_budget_exceeded", (error as MeerBotError).code)
        assertEquals(Res.string.meerbot_err_quota, error.messageRes)
    }

    /**
     * Сборщик медленнее сети (занятый главный поток): к обрыву кадры уже прочитаны и ждут в
     * буфере `flowOn`. Они обязаны дойти до ошибки — раньше упавший апстрим отменял сборщика,
     * и буфер пропадал вместе с хвостом ответа.
     */
    @Test
    fun `обрыв посреди потока не теряет полученное`() = runBlocking {
        server.enqueue(registerResponse())
        // MockWebServer отдаёт половину тела и рвёт соединение: значимые кадры — в первой
        // половине, дальше заполнитель.
        server.enqueue(
            sse(
                "data: {\"choices\":[{\"delta\":{\"content\":\"на\"}}]}\n\n" +
                    "data: {\"choices\":[{\"delta\":{\"content\":\"ча\"}}]}\n\n" +
                    "event: heartbeat\ndata: {}\n\n".repeat(40)
            ).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
        )

        val received = mutableListOf<ChatStreamEvent>()
        val error = runCatching {
            client().sendMessage("привет").collect {
                received += it
                delay(20)
            }
        }.exceptionOrNull()

        assertTrue("ожидали сетевую ошибку, получили $error", error is MeerBotError.Network)
        assertEquals(
            listOf("на", "ча"),
            received.filterIsInstance<ChatStreamEvent.ContentDelta>().map { it.text },
        )
    }

    @Test
    fun `ошибка в потоке приходит событием, а не исключением`() = runBlocking {
        server.enqueue(registerResponse())
        server.enqueue(sse("event: error\ndata: {\"code\":\"ai_unavailable\",\"message\":\"нет\"}\n\n"))

        val events = client().sendMessage("привет").toList()

        assertEquals(ChatStreamEvent.ServerError("ai_unavailable", "нет"), events.single())
    }

    // ─── История ──────────────────────────────────────────────────────────────────────────

    @Test
    fun `история догоняется вместе с режимом диалога`() = runBlocking {
        server.enqueue(registerResponse())
        server.enqueue(
            MockResponse().setBody(
                """{"messages":[
                   {"id":1,"role":"user","content":"привет","createdAt":"2026-08-14T10:00:00.000Z"},
                   {"id":2,"role":"assistant","content":"на связи","authorName":"Марат","createdAt":"2026-08-14T10:00:01.000Z"}
                ],"hasMore":false,"mode":"human"}"""
            )
        )
        val api = client()

        val page = api.history()

        assertEquals(2, page.messages.size)
        assertEquals(ChatMode.Human, page.mode)
        // Имя автора обязано доехать: иначе ответ менеджера в ленте выглядит как ответ ИИ.
        assertEquals("Марат", page.messages[1].authorName)
        assertEquals(2L, api.lastMessageId)

        server.takeRequest()
        val request = server.takeRequest()
        assertTrue(request.path!!.startsWith("/api/v1/mobile/messages?"))
        // Диалог в запросе не указывается — сервер знает его по устройству.
        assertTrue(!request.path!!.contains("conversationId"))
        assertEquals("Bearer jwt-1", request.getHeader("Authorization"))
    }

    @Test
    fun `страница старых по before не двигает курсор догона`() = runBlocking {
        server.enqueue(registerResponse())
        server.enqueue(MockResponse().setBody("""{"messages":[{"id":20,"role":"user","content":"новое","createdAt":"2026-08-14T10:00:00.000Z"}],"hasMore":true,"mode":"ai"}"""))
        server.enqueue(MockResponse().setBody("""{"messages":[{"id":5,"role":"user","content":"старое","createdAt":"2026-08-13T10:00:00.000Z"}],"hasMore":false,"mode":"ai"}"""))
        val api = client()

        api.history(limit = 3)
        val older = api.history(before = 20, limit = 20)

        assertEquals(5L, older.messages.single().id)
        assertEquals(20L, api.lastMessageId)
        server.takeRequest()
        assertTrue(server.takeRequest().path!!.contains("limit=3"))
        val olderPath = server.takeRequest().path!!
        assertTrue(olderPath.contains("before=20"))
        assertTrue(olderPath.contains("limit=20"))
        assertTrue(!olderPath.contains("since"))
    }

    @Test
    fun `пустая история — не ошибка`() = runBlocking {
        server.enqueue(registerResponse())
        server.enqueue(MockResponse().setBody("""{"messages":[],"hasMore":false,"mode":"ai"}"""))

        val page = client().history()

        assertTrue(page.messages.isEmpty())
        assertEquals(ChatMode.Ai, page.mode)
    }

    @Test
    fun `история несёт вложения строки`() = runBlocking {
        server.enqueue(registerResponse())
        server.enqueue(
            MockResponse().setBody(
                """{"messages":[
                   {"id":1,"role":"user","content":"вот файл","createdAt":"2026-08-14T10:00:00.000Z",
                    "attachments":[{"mediaId":"m1","kind":"document","mime":"application/pdf","fileName":"doc.pdf","size":10}]}
                ],"hasMore":false,"mode":"ai"}"""
            )
        )

        val page = client().history()

        assertEquals(1, page.messages[0].attachments.size)
        val att = page.messages[0].attachments.single()
        assertEquals("m1", att.mediaId)
        assertEquals("doc.pdf", att.fileName)
        assertEquals("document", att.kind)
        assertEquals(10L, att.size)
    }

    @Test
    fun `история несёт рассылку с кнопками`() = runBlocking {
        server.enqueue(registerResponse())
        server.enqueue(
            MockResponse().setBody(
                """{"messages":[
                   {"id":5,"role":"system","authorKind":"system","content":"Подписка продлена",
                    "createdAt":"2026-12-07T10:00:00.000Z",
                    "buttons":[{"text":"Открыть","url":"myapp://plan"},{"text":"","url":"https://example.com"}]},
                   {"id":6,"role":"assistant","authorKind":"ai","content":"ок","createdAt":"2026-12-07T10:01:00.000Z"}
                ],"hasMore":false,"mode":"ai"}"""
            )
        )

        val page = client().history()

        val broadcast = page.messages[0]
        assertTrue(broadcast.isBroadcast)
        assertEquals(listOf(MessageButton("Открыть", "myapp://plan")), broadcast.buttons)
        assertTrue(page.messages[1].buttons.isEmpty())
        assertFalse(page.messages[1].isBroadcast)
    }

    // ─── Вложения ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `загрузка вложения идёт multipart в свой роут с Bearer`() = runBlocking {
        server.enqueue(registerResponse())
        server.enqueue(
            MockResponse().setBody(
                """{"uploadId":"up_1","status":"ready","kind":"image","mime":"image/png","fileName":"a.png","size":3}"""
            )
        )
        val api = client()

        val result = api.uploadAttachment(byteArrayOf(1, 2, 3), "a.png", "image/png")

        assertEquals("up_1", result.uploadId)
        assertEquals("image", result.kind)
        assertEquals(3L, result.size)
        server.takeRequest() // рукопожатие
        val req = server.takeRequest()
        assertEquals("/api/v1/mobile/upload", req.path)
        assertEquals("POST", req.method)
        assertEquals("Bearer jwt-1", req.getHeader("Authorization"))
        assertTrue(req.getHeader("Content-Type")!!.startsWith("multipart/form-data"))
        val body = req.body.readUtf8()
        assertTrue("поле file обязано быть", body.contains("name=\"file\""))
        assertTrue("имя файла обязано доехать", body.contains("a.png"))
    }

    @Test
    fun `отказ загрузки отдаёт машинный код`() = runBlocking {
        server.enqueue(registerResponse())
        server.enqueue(errorResponse(415, "mime_not_allowed"))

        val error = runCatching {
            client().uploadAttachment(byteArrayOf(1), "a.exe", "application/octet-stream")
        }.exceptionOrNull()

        assertEquals("mime_not_allowed", (error as MeerBotError).code)
    }

    @Test
    fun `отправка с вложениями несёт uploadIds`() = runBlocking {
        server.enqueue(registerResponse())
        server.enqueue(sse("data: [DONE]\n\n"))
        val api = client()

        api.sendMessage("", clientMessageId = null, uploadIds = listOf("u1", "u2")).toList()

        server.takeRequest() // рукопожатие
        val body = JSONObject(server.takeRequest().body.readUtf8())
        // message может быть пустым при непустых uploadIds.
        assertEquals("", body.getString("message"))
        val ids = body.getJSONArray("uploadIds")
        assertEquals(2, ids.length())
        assertEquals("u1", ids.getString(0))
        assertEquals("u2", ids.getString(1))
    }

    @Test
    fun `отправка без вложений поле uploadIds не шлёт`() = runBlocking {
        server.enqueue(registerResponse())
        server.enqueue(sse("data: [DONE]\n\n"))

        client().sendMessage("привет").toList()

        server.takeRequest()
        val body = JSONObject(server.takeRequest().body.readUtf8())
        assertTrue("старый текстовый путь не должен обрасти полем", !body.has("uploadIds"))
    }

    @Test
    fun `скачивание медиа идёт по своему роуту с Bearer`() = runBlocking {
        server.enqueue(registerResponse())
        server.enqueue(MockResponse().setBody("PNGDATA"))
        val api = client()

        val bytes = api.fetchMedia(messageId = 77, mediaId = "m1")

        assertEquals("PNGDATA", String(bytes))
        server.takeRequest() // рукопожатие
        val req = server.takeRequest()
        assertEquals("/api/v1/mobile/media/77/m1", req.path)
        assertEquals("Bearer jwt-1", req.getHeader("Authorization"))
    }

    // ─── Разбор служебного ────────────────────────────────────────────────────────────────

    @Test
    fun `неизвестная форма ошибки не теряет статус`() {
        val error = ApiClient.decodeError(503, "<html>gateway</html>")
        assertEquals("http_503", error.code)
        assertEquals(503, error.status)
    }

    @Test
    fun `метка времени разбирается с миллисекундами и без`() {
        assertEquals(
            ApiClient.parseTimestamp("2026-08-14T10:00:00.000Z"),
            ApiClient.parseTimestamp("2026-08-14T10:00:00Z"),
        )
    }

    @Test
    fun `рукопожатие без токена — некорректный ответ`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"deviceId":"1"}"""))

        val error = runCatching { client().openSession() }.exceptionOrNull()

        assertTrue(error is MeerBotError.InvalidResponse)
    }

    @Test
    fun `нет сети — сетевая ошибка, а не падение`() = runBlocking {
        server.shutdown()

        val error = runCatching { client().openSession() }.exceptionOrNull()

        if (error !is MeerBotError.Network) fail("ожидали Network, получили $error")
        assertEquals("network_io", (error as MeerBotError).code)
    }

    // ─── Счётчик identity ─────────────────────────────────────────────────────────────────

    @Test
    fun `рукопожатие несёт счётчик identity, и выход его поднимает`() = runBlocking {
        server.enqueue(registerResponse())
        server.enqueue(registerResponse(jwt = "jwt-2"))
        val seq = InMemoryIdentitySeqStore()
        val api = client(seq = seq)

        api.openSession()
        // Ноль тоже отправляется: сервер отличает клиента, который умеет порядок, от старого.
        assertEquals(0L, registerBody().getLong("identitySeq"))

        api.logout()
        api.openSession()

        assertEquals(seq.value, registerBody().getLong("identitySeq"))
        assertTrue(seq.value > 0L)
    }

    /**
     * Локальный счётчик потерян (данные приложения стёрли без `reset()`): сервер сообщает свой,
     * и запрос, который он счёл устаревшим, ни токен, ни выход не применил. Сессию сохранять
     * нельзя — повтор уходит с догнанным счётчиком.
     */
    @Test
    fun `серверный счётчик больше отправленного — попытка отброшена, повтор уходит с ним`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"deviceId":"42","jwt":"jwt-stale","expiresIn":900,"identity":{"status":"not_provided","seq":5}}"""
            ),
        )
        server.enqueue(registerResponse(jwt = "jwt-fresh"))
        val seq = InMemoryIdentitySeqStore()

        val session = client(seq = seq).openSession()

        assertEquals("jwt-fresh", session.jwt)
        assertEquals(5L, seq.value)
        assertEquals(0L, registerBody().getLong("identitySeq"))
        assertEquals(5L, registerBody().getLong("identitySeq"))
    }

    @Test
    fun `серверный счётчик не больше отправленного сессию не отбрасывает`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"deviceId":"42","jwt":"jwt-1","expiresIn":900,"identity":{"status":"linked","seq":3}}"""
            ),
        )
        val seq = InMemoryIdentitySeqStore()
        seq.raiseTo(3L)

        assertEquals("jwt-1", client(seq = seq).openSession().jwt)
        assertEquals(1, server.requestCount)
        assertEquals(3L, seq.value)
    }

    // ─── Временный отказ сервера (503) ────────────────────────────────────────────────────

    @Test
    fun `рукопожатие после 503 повторяется один раз с паузой из Retry-After`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "2").setBody("""{"error":{"code":"registration_conflict"}}"""))
        server.enqueue(registerResponse(jwt = "jwt-after-503"))
        val api = client()
        val delays = mutableListOf<Long>()
        api.unavailableRetryDelay = { delays += it }

        assertEquals("jwt-after-503", api.openSession().jwt)

        assertEquals(2, server.requestCount)
        assertEquals(1, delays.size)
        // Пауза — из заголовка плюс разброс, а не сон наугад.
        assertTrue("пауза ${delays[0]}", delays[0] in 2_000L..2_250L)
    }

    @Test
    fun `второй 503 подряд отдаётся ошибкой вызывающему`() = runBlocking {
        repeat(2) { server.enqueue(MockResponse().setResponseCode(503).setBody("""{"error":{"code":"registration_conflict"}}""")) }
        val api = client()
        val delays = mutableListOf<Long>()
        api.unavailableRetryDelay = { delays += it }

        val error = runCatching { api.openSession() }.exceptionOrNull()

        assertEquals(503, (error as MeerBotError.Http).status)
        assertEquals(2, server.requestCount)
        assertEquals(1, delays.size)
    }

    @Test
    fun `пауза после 503 — секунда без заголовка и не больше пяти секунд с ним`() {
        assertTrue(ApiClient.unavailableDelayMs(null) in 1_000L..1_250L)
        assertTrue(ApiClient.unavailableDelayMs("0") in 0L..250L)
        assertTrue(ApiClient.unavailableDelayMs("3") in 3_000L..3_250L)
        // Потолок: держать отправку минуту нельзя.
        assertTrue(ApiClient.unavailableDelayMs("60") in 5_000L..5_250L)
        // HTTP-дата вместо секунд и мусор — умолчание, а не ноль и не падение.
        assertTrue(ApiClient.unavailableDelayMs("Wed, 21 Oct 2026 07:28:00 GMT") in 1_000L..1_250L)
        assertTrue(ApiClient.unavailableDelayMs("-5") in 0L..250L)
    }

    @Test
    fun `поток после 503 повторяется один раз и не теряет clientMessageId`() = runBlocking {
        server.enqueue(registerResponse())
        server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "1").setBody("""{"error":{"code":"ai_unavailable"}}"""))
        server.enqueue(sse("event: meta\ndata: {\"conversationId\":7,\"mode\":\"ai\"}\n\ndata: [DONE]\n\n"))
        val api = client()
        val delays = mutableListOf<Long>()
        api.unavailableRetryDelay = { delays += it }

        val events = api.sendMessage("привет", CLIENT_ID).toList()

        assertEquals(2, events.size)
        assertEquals(1, delays.size)
        server.takeRequest() // рукопожатие
        assertEquals(CLIENT_ID, JSONObject(server.takeRequest().body.readUtf8()).getString("clientMessageId"))
        assertEquals(CLIENT_ID, JSONObject(server.takeRequest().body.readUtf8()).getString("clientMessageId"))
    }

    @Test
    fun `второй 503 в потоке отдаётся ошибкой`() = runBlocking {
        server.enqueue(registerResponse())
        repeat(2) { server.enqueue(MockResponse().setResponseCode(503).setBody("""{"error":{"code":"ai_unavailable"}}""")) }
        val api = client()
        api.unavailableRetryDelay = { }

        val error = runCatching { api.sendMessage("привет", CLIENT_ID).toList() }.exceptionOrNull()

        assertEquals(503, (error as MeerBotError.Http).status)
        assertEquals(3, server.requestCount)
    }

    // ─── Идемпотентная отправка ───────────────────────────────────────────────────────────

    @Test
    fun `публичная отправка идёт без clientMessageId`() = runBlocking {
        server.enqueue(registerResponse())
        server.enqueue(sse("data: [DONE]\n\n"))

        client().sendMessage("привет").toList()

        server.takeRequest()
        assertFalse(JSONObject(server.takeRequest().body.readUtf8()).has("clientMessageId"))
    }

    /** Повтор после переподключения — тот же id: иначе сервер сохранил бы сообщение дважды. */
    @Test
    fun `повтор после протухшего токена несёт тот же clientMessageId`() = runBlocking {
        server.enqueue(registerResponse(jwt = "jwt-old"))
        server.enqueue(errorResponse(401, "jwt_expired"))
        server.enqueue(registerResponse(jwt = "jwt-new"))
        server.enqueue(sse("data: [DONE]\n\n"))

        client().sendMessage("привет", CLIENT_ID).toList()

        assertEquals(4, server.requestCount)
        server.takeRequest()
        val first = server.takeRequest()
        server.takeRequest()
        val second = server.takeRequest()
        assertEquals(CLIENT_ID, JSONObject(first.body.readUtf8()).getString("clientMessageId"))
        assertEquals("Bearer jwt-old", first.getHeader("Authorization"))
        assertEquals(CLIENT_ID, JSONObject(second.body.readUtf8()).getString("clientMessageId"))
        assertEquals("Bearer jwt-new", second.getHeader("Authorization"))
    }

    @Test
    fun `история несёт clientMessageId строк пользователя`() = runBlocking {
        server.enqueue(registerResponse())
        server.enqueue(
            MockResponse().setBody(
                """{"messages":[
                   {"id":1,"role":"user","content":"привет","clientMessageId":"A1B2C3D4-1111-4222-8333-444455556666","createdAt":"2026-08-14T10:00:00.000Z"},
                   {"id":2,"role":"user","content":"старое","clientMessageId":null,"createdAt":"2026-08-14T10:00:01.000Z"},
                   {"id":3,"role":"assistant","content":"на связи","createdAt":"2026-08-14T10:00:02.000Z"}
                ],"hasMore":false,"mode":"ai"}"""
            )
        )

        val page = client().history()

        assertEquals(CLIENT_ID, page.messages[0].clientMessageId)
        // Строка старого сервера ключ несёт пустым — поддержка от этого не пропадает.
        assertNull(page.messages[1].clientMessageId)
        assertNull(page.messages[2].clientMessageId)
        assertTrue(page.clientMessageIdsSupported)
    }

    @Test
    fun `история старого сервера поддержки не заявляет`() = runBlocking {
        server.enqueue(registerResponse())
        server.enqueue(
            MockResponse().setBody(
                """{"messages":[
                   {"id":1,"role":"user","content":"привет","createdAt":"2026-08-14T10:00:00.000Z"},
                   {"id":2,"role":"assistant","content":"на связи","createdAt":"2026-08-14T10:00:01.000Z"}
                ],"hasMore":false,"mode":"ai"}"""
            )
        )

        val page = client().history()

        assertFalse(page.clientMessageIdsSupported)
        assertNull(page.messages[0].clientMessageId)
    }

    // ─── Другое устройство в ответе ───────────────────────────────────────────────────────

    /**
     * Сервер завёл другую строку устройства (восстановил отставную, отвязал прежнюю): тред у неё
     * другой, а id сообщений глобальные — курсор прежнего треда пропустил бы часть нового.
     */
    @Test
    fun `другое устройство в ответе поднимает ревизию и сбрасывает диалог`() = runBlocking {
        server.enqueue(registerResponse())
        server.enqueue(MockResponse().setBody("""{"deviceId":"43","jwt":"jwt-2","expiresIn":900,"identity":{"status":"linked"}}"""))
        val api = client()

        api.openSession()
        api.rememberConversationId(77)
        assertEquals(0, api.deviceRevision)

        api.invalidateToken()
        api.openSession()

        assertEquals(1, api.deviceRevision)
        assertNull(api.conversationId)
    }

    @Test
    fun `то же устройство ревизию не двигает`() = runBlocking {
        server.enqueue(registerResponse())
        server.enqueue(registerResponse(jwt = "jwt-2"))
        val api = client()

        api.openSession()
        api.rememberConversationId(77)
        api.invalidateToken()
        api.openSession()

        assertEquals(0, api.deviceRevision)
        assertEquals(77L, api.conversationId)
    }

    private companion object {
        const val VISITOR = "11111111-1111-1111-1111-111111111111"
        /** UUID v4 в нижнем регистре — ровно то, что принимает сервер. */
        const val CLIENT_ID = "a1b2c3d4-1111-4222-8333-444455556666"
        const val INSTALLATION = "and-22222222-2222-2222-2222-222222222222"
    }
}
