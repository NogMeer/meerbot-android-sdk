package ru.meerbot.sdk

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import ru.meerbot.sdk.internal.MainThreadSerialExecutor
import ru.meerbot.sdk.internal.MeerBotCore
import java.util.concurrent.ConcurrentHashMap

/**
 * Фоновый опрос desktop: без переписки в сеть не ходит вовсе, с перепиской — путь `refresh()`,
 * отметки прочитанного ложатся в хранилище хоста под `meerbot_*`.
 */
class MeerBotBackgroundRefreshTest {

    private class MapStore : MeerBotSecureStore {
        val values = ConcurrentHashMap<String, String>()
        override fun get(key: String): String? = values[key]
        override fun put(key: String, value: String) {
            values[key] = value
        }
        override fun remove(key: String) {
            values.remove(key)
        }
    }

    private val store = MapStore()
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        MeerBotCore.executorOverride = MainThreadSerialExecutor(isMainThread = { true }, postToMain = { it.run() })
    }

    @After
    fun tearDown() {
        MeerBot.stopBackgroundRefresh()
        MeerBot.reset()
        MeerBotCore.backgroundIntervalOverrideMs = null
        MeerBotCore.executorOverride = null
        server.shutdown()
    }

    private fun configure() {
        MeerBot.configure("pk_live_mobile", store, MeerBotAppInfo("1.4.2"), baseUrl = server.url("/").toString().trimEnd('/'))
    }

    @Test
    fun `без переписки фоновый опрос не делает ни одного запроса`() {
        configure()
        MeerBotCore.backgroundIntervalOverrideMs = 20
        MeerBot.startBackgroundRefresh(intervalSeconds = 1)

        assertNull(runBlocking { MeerBotCore.backgroundTick() })
        Thread.sleep(300)

        assertEquals(0, server.requestCount)
        assertEquals(0, MeerBot.unreadCount.value)
    }

    @Test
    fun `без configure тик ничего не делает`() {
        assertNull(runBlocking { MeerBotCore.backgroundTick() })
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `с перепиской тик догоняет ленту и считает непрочитанные`() {
        store.values["meerbot_has_conversation"] = "true"
        store.values["meerbot_last_read_id"] = "10"
        store.values["meerbot_last_seen_id"] = "10"
        server.enqueue(
            MockResponse().setBody(
                """{"deviceId":"42","jwt":"jwt-1","expiresIn":900,"attestationRequired":false,"identity":{"status":"not_provided"}}"""
            )
        )
        server.enqueue(
            MockResponse().setBody(
                """{"messages":[{"id":10,"role":"assistant","authorKind":"manager","content":"старое","createdAt":"2026-10-15T10:00:00.000Z"},""" +
                    """{"id":11,"role":"assistant","authorKind":"manager","authorName":"Анна","content":"новое","createdAt":"2026-10-15T10:01:00.000Z"}],""" +
                    """"hasMore":false,"mode":"human"}"""
            )
        )
        configure()

        assertNull(runBlocking { MeerBotCore.backgroundTick() })

        assertEquals(2, server.requestCount)
        assertEquals(1, MeerBot.unreadCount.value)
        assertEquals("11", store.values["meerbot_last_seen_id"])
        assertEquals("10", store.values["meerbot_last_read_id"])
    }

    @Test
    fun `reset стирает отметки прочитанного вместе с остальными ключами SDK`() {
        store.values["meerbot_has_conversation"] = "true"
        store.values["meerbot_last_read_id"] = "10"
        store.values["meerbot_last_seen_id"] = "11"
        configure()

        MeerBot.reset()

        assertEquals(emptyMap<String, String>(), store.values.toMap())
    }
}
