package ru.meerbot.sdk

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import ru.meerbot.sdk.internal.MainThreadSerialExecutor
import ru.meerbot.sdk.internal.MeerBotCore
import java.util.concurrent.ConcurrentHashMap

/**
 * Desktop-`MeerBot`: настройка через хранилище хоста. Очередь главного потока подменена
 * синхронной — тест проверяет, ЧТО лежит в хранилище, а не порядок (его держит MeerBotRoutingTest).
 */
class MeerBotDesktopTest {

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

    @Before
    fun setUp() {
        MeerBotCore.executorOverride = MainThreadSerialExecutor(isMainThread = { true }, postToMain = { it.run() })
    }

    @After
    fun tearDown() {
        MeerBot.reset()
        MeerBotCore.executorOverride = null
    }

    @Test
    fun `configure заводит визитора и установку win- в хранилище хоста и не ходит в сеть`() {
        MeerBot.configure("pk_live_mobile", store, MeerBotAppInfo("1.4.2"), baseUrl = "http://127.0.0.1:9")

        assertNotNull(MeerBot.chatController())
        assertEquals(36, store.values["meerbot_visitor_uuid"]?.length)
        assertTrue(store.values["meerbot_installation_id"]!!.startsWith("win-"))
    }

    @Test
    fun `повторный configure сохраняет установку — переписка не начинается заново`() {
        MeerBot.configure("pk_live_mobile", store, MeerBotAppInfo("1.4.2"), baseUrl = "http://127.0.0.1:9")
        val installation = store.values["meerbot_installation_id"]

        MeerBot.configure("pk_live_mobile", store, MeerBotAppInfo("1.4.3"), baseUrl = "http://127.0.0.1:9")

        assertEquals(installation, store.values["meerbot_installation_id"])
    }

    @Test
    fun `выход после настройки ложится в хранилище хоста синхронно`() {
        MeerBot.configure("pk_live_mobile", store, MeerBotAppInfo("1.4.2"), baseUrl = "http://127.0.0.1:9")

        MeerBot.identify(null)

        assertEquals("true", store.values["meerbot_pending_logout"])
        // Запись выхода (+1) и применение выхода (+1): повторный шаг безвреден, сервер сравнивает «меньше».
        assertEquals("2", store.values["meerbot_identity_seq"])
    }

    @Test
    fun `reset стирает ключи SDK, но не чужие`() {
        store.values["host_token"] = "secret"
        MeerBot.configure("pk_live_mobile", store, MeerBotAppInfo("1.4.2"), baseUrl = "http://127.0.0.1:9")

        MeerBot.reset()

        assertNull(MeerBot.chatController())
        assertEquals(mapOf("host_token" to "secret"), store.values.toMap())
    }
}
