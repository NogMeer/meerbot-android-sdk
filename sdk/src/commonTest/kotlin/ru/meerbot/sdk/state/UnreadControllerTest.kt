package ru.meerbot.sdk.state

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import ru.meerbot.sdk.MeerBotIncoming
import ru.meerbot.sdk.network.ApiClient
import ru.meerbot.sdk.network.MeerBotConfiguration
import ru.meerbot.sdk.testing.TestMainThread
import java.util.concurrent.TimeUnit

/**
 * Догон при закрытом экране, события новых входящих и догрузка до первого непрочитанного —
 * через настоящий контроллер против MockWebServer.
 */
class UnreadControllerTest {

    private lateinit var server: MockWebServer
    private val main = TestMainThread()
    private lateinit var scope: CoroutineScope
    private val markers = InMemoryReadMarkers()
    private val unread = MutableStateFlow(0)
    private val events = MutableSharedFlow<MeerBotIncoming>(replay = 100)

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        scope = CoroutineScope(SupervisorJob() + main.dispatcher)
    }

    @After
    fun tearDown() {
        scope.cancel()
        main.close()
        server.shutdown()
    }

    private fun controller(): ChatController = ChatController(
        ApiClient(
            config = MeerBotConfiguration(
                apiKey = "pk_live_mobile",
                baseUrl = server.url("/").toString().trimEnd('/'),
                sdkVersion = "0.6.0-test",
            ),
            visitorUuid = "11111111-1111-1111-1111-111111111111",
            installationId = "win-22222222-2222-2222-2222-222222222222",
        ),
        scope,
        ReadTracker(markers, unread, events),
    )

    private fun register() = MockResponse().setBody(
        """{"deviceId":"42","jwt":"jwt-1","expiresIn":900,"attestationRequired":false,"identity":{"status":"not_provided"}}"""
    )

    private fun row(id: Long, role: String = "assistant") =
        """{"id":$id,"role":"$role","authorKind":${if (role == "assistant") "\"manager\"" else "null"},""" +
            """"authorName":"Анна","content":"ответ $id","createdAt":"2026-10-15T10:00:${"%02d".format(id % 60)}.000Z"}"""

    private fun history(ids: List<Long>, hasMore: Boolean = false, role: (Long) -> String = { "assistant" }) =
        MockResponse().setBody(
            """{"messages":[${ids.joinToString(",") { row(it, role(it)) }}],"hasMore":$hasMore,"mode":"human"}"""
        )

    private val emitted: List<Long> get() = events.replayCache.map { it.id }

    @Test
    fun `без переписки догон при закрытом экране не делает ни одного запроса`() {
        val controller = controller()

        val error = main.runSuspending { controller.refreshNow(silent = true) }

        assertNull(error)
        assertEquals(0, server.requestCount)
        assertTrue(emitted.isEmpty())
    }

    @Test
    fun `с перепиской — рукопожатие и история, новые входящие уходят событием по разу`() {
        markers.hasConversation = true
        markers.lastReadId = 10
        markers.lastSeenId = 10
        server.enqueue(register())
        server.enqueue(history(listOf(10, 11, 12)))
        val controller = controller()

        assertNull(main.runSuspending { controller.refreshNow(silent = true) })

        assertEquals(listOf(11L, 12L), emitted)
        assertEquals(2, unread.value)
        assertEquals("ответ 11", events.replayCache.first().preview)

        // Повторный догон приносит те же строки — событий больше нет.
        server.enqueue(history(emptyList()))
        assertNull(main.runSuspending { controller.refreshNow(silent = true) })
        assertEquals(listOf(11L, 12L), emitted)
        assertEquals(2, unread.value)
    }

    @Test
    fun `открытие экрана обнуляет счётчик и событий не шлёт`() {
        markers.hasConversation = true
        markers.lastReadId = 10
        markers.lastSeenId = 10
        server.enqueue(register())
        server.enqueue(history(listOf(10, 11)))
        val controller = controller()
        main.runSuspending { controller.refreshNow(silent = true) }
        assertEquals(1, unread.value)

        server.enqueue(history(listOf(13)))
        main.runSuspending {
            withTimeout(5_000) {
                // start() — с «главного» потока теста; догон уходит в scope.
                controller.start()
                // Счётчик сброшен уже для видимой строки 11, ещё до получения страницы с 13.
                assertEquals(0, unread.value)
                controller.state.first { s -> s.messages.any { it.serverId == 13L } }
            }
        }
        // Подписчик ленты может возобновиться прямо внутри mergeHistory, до observeFeed.
        // Следующая задача на том же главном потоке читает уже обработанную страницу целиком.
        main.run {
            assertEquals(0, unread.value)
            assertEquals(listOf(11L), emitted)
            assertEquals(10L, controller.unreadAnchor.value)
            assertEquals(13L, markers.lastReadId)
            assertEquals(13L, markers.lastSeenId)
            controller.stop()
        }
    }

    @Test
    fun `сбой рукопожатия при закрытом экране возвращается ошибкой и экран не красит`() {
        markers.hasConversation = true
        server.enqueue(MockResponse().setResponseCode(500).setBody("""{"error":{"code":"internal","message":"x"}}"""))
        val controller = controller()

        val error = main.runSuspending { controller.refreshNow(silent = true) }

        assertTrue(error != null)
        assertNull(controller.state.value.connectionError)
        assertEquals(false, controller.state.value.ready)
    }

    @Test
    fun `старт ленты догружает старые страницы до первого непрочитанного`() {
        markers.hasConversation = true
        markers.lastReadId = 5
        markers.lastSeenId = 5
        server.enqueue(register())
        // Хвост: 3 строки, выше есть старее.
        server.enqueue(history(listOf(20, 21, 22), hasMore = true))
        // Первая страница старых ещё не доходит до отметки, вторая — доходит.
        server.enqueue(history(listOf(12, 13, 14), hasMore = true, role = { if (it == 12L) "user" else "assistant" }))
        server.enqueue(history(listOf(4, 5, 6), hasMore = true))
        val controller = controller()

        assertNull(main.runSuspending { controller.refreshNow(silent = true) })

        server.takeRequest(1, TimeUnit.SECONDS) // register
        assertTrue(server.takeRequest(1, TimeUnit.SECONDS)!!.path!!.contains("limit=3"))
        assertTrue(server.takeRequest(1, TimeUnit.SECONDS)!!.path!!.contains("before=20"))
        assertTrue(server.takeRequest(1, TimeUnit.SECONDS)!!.path!!.contains("before=12"))
        assertEquals(4, server.requestCount)

        val feed = controller.state.value.messages
        assertEquals(listOf(4L, 5L, 6L, 12L, 13L, 14L, 20L, 21L, 22L), feed.map { it.serverId })
        assertTrue(controller.state.value.hasOlder)
        // Непрочитанные — входящие новее 5 (12 — строка пользователя); первое из них — id 6.
        assertEquals(6, unread.value)
        assertEquals(2, firstUnreadIndex(feed, 5))
        // Одним слиянием: события по возрастанию, без пропуска догруженных старых.
        assertEquals(listOf(6L, 13L, 14L, 20L, 21L, 22L), emitted)
    }

    @Test
    fun `догрузка ограничена — открываемся на самом старом загруженном непрочитанном`() {
        markers.hasConversation = true
        markers.lastReadId = 1
        markers.lastSeenId = 1
        server.enqueue(register())
        server.enqueue(history(listOf(100, 101, 102), hasMore = true))
        repeat(ChatController.MAX_UNREAD_BACKFILL_PAGES) { page ->
            val top = 99L - page * 3
            server.enqueue(history(listOf(top - 2, top - 1, top), hasMore = true))
        }
        val controller = controller()

        assertNull(main.runSuspending { controller.refreshNow(silent = true) })

        assertEquals(1 + 1 + ChatController.MAX_UNREAD_BACKFILL_PAGES, server.requestCount)
        val feed = controller.state.value.messages
        assertEquals(0, firstUnreadIndex(feed, 1))
        assertTrue(controller.state.value.hasOlder)
    }
}
