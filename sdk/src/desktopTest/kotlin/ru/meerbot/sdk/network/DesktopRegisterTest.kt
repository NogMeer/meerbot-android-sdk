package ru.meerbot.sdk.network

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Рукопожатие desktop: `platform = windows` (не маскировка под Android) и device-контекст из
 * системных свойств JVM и `MeerBotAppInfo` хоста.
 */
class DesktopRegisterTest {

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

    private fun config() = MeerBotConfiguration(
        apiKey = "pk_live_mobile",
        baseUrl = server.url("/").toString().trimEnd('/'),
        sdkVersion = "0.6.0-test",
        appVersion = "1.4.2",
        appBuild = "142",
    )

    @Test
    fun `device-контекст desktop — ОС из системных свойств, версия от хоста`() {
        val props = mapOf("os.name" to "Windows 11", "os.version" to "10.0")

        val fields = ClientPlatform.normalizeDeviceFields(DesktopDeviceContext.collect(config(), props::get))

        assertEquals("1.4.2", fields["appVersion"])
        assertEquals("142", fields["appBuild"])
        assertEquals("Windows 11", fields["model"])
        assertEquals("10.0", fields["osVersion"])
        assertTrue(fields.containsKey("locale"))
        assertTrue(fields.containsKey("timezone"))
    }

    @Test
    fun `без версии от хоста поля версии не уходят вовсе`() {
        val fields = ClientPlatform.normalizeDeviceFields(
            DesktopDeviceContext.collect(MeerBotConfiguration(apiKey = "k"), mapOf("os.name" to "Windows 10")::get),
        )

        assertFalse(fields.containsKey("appVersion"))
        assertFalse(fields.containsKey("appBuild"))
        assertFalse(fields.containsKey("osVersion"))
    }

    @Test
    fun `рукопожатие desktop несёт platform windows и device`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"deviceId":"42","jwt":"jwt-1","expiresIn":900,"identity":{"status":"not_provided"}}""",
            ),
        )
        val api = ApiClient(
            config(),
            "11111111-1111-1111-1111-111111111111",
            "win-22222222-2222-2222-2222-222222222222",
            ApiClient.defaultHttpClient(),
            InMemoryLogoutFlagStore(),
            InMemoryIdentitySeqStore(),
            desktopClientPlatform(),
        )

        api.openSession()

        val body = JSONObject(server.takeRequest().body.readUtf8())
        assertEquals("windows", body.getString("platform"))
        assertEquals("win-22222222-2222-2222-2222-222222222222", body.getString("deviceToken"))
        val device = body.getJSONObject("device")
        assertEquals("1.4.2", device.getString("appVersion"))
        assertEquals(System.getProperty("os.name").take(64), device.getString("model"))
    }
}
