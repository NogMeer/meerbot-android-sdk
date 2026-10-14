package ru.meerbot.sdk.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import ru.meerbot.sdk.resources.*
import ru.meerbot.sdk.network.ApiClient
import ru.meerbot.sdk.network.MeerBotConfiguration
import ru.meerbot.sdk.state.ChatController

/**
 * Экран против настоящего состояния и настоящего (замоканного) сервера.
 *
 * Юнит-тесты проверяют поведение контроллера, но не то, что экран к нему подключён — а
 * ровно эта связка и была разорвана в каркасе (кнопка отправки звала демо-заглушку).
 * Гоняется на устройстве: `./gradlew :sdk:connectedDebugAndroidTest`.
 *
 * Тексты берутся ресурсами, а не литералами: тесты не должны зависеть от локали устройства.
 */
@RunWith(AndroidJUnit4::class)
class ChatScreenTest {

    @get:Rule
    val compose = createComposeRule()

    private lateinit var server: MockWebServer
    private lateinit var scope: CoroutineScope

    /** Текст ресурса SDK в текущей локали — тем же механизмом (CMP resources), что и экран. */
    private fun str(res: StringResource): String = runBlocking { getString(res) }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    }

    @After
    fun tearDown() {
        scope.cancel()
        server.shutdown()
    }

    private fun register() = MockResponse().setBody(
        """{"deviceId":"42","jwt":"jwt-1","expiresIn":900,"identity":{"status":"not_provided"}}"""
    )

    private fun history(mode: String = "ai", messages: String = "") = MockResponse().setBody(
        """{"messages":[$messages],"hasMore":false,"mode":"$mode"}"""
    )

    private fun sse(body: String) = MockResponse()
        .setHeader("Content-Type", "text/event-stream")
        .setBody(body)

    private fun showScreen() {
        val controller = ChatController(
            client = ApiClient(
                config = MeerBotConfiguration(
                    apiKey = "pk_live_mobile",
                    baseUrl = server.url("/").toString().trimEnd('/'),
                    sdkVersion = "0.2.0-test",
                ),
                visitorUuid = "11111111-1111-1111-1111-111111111111",
                installationId = "and-22222222-2222-2222-2222-222222222222",
            ),
            scope = scope,
        )
        compose.setContent {
            MaterialTheme {
                ChatScreen(controller = controller)
            }
        }
    }

    @Test
    fun прошлая_переписка_подтягивается_при_открытии() {
        server.enqueue(register())
        server.enqueue(
            history(messages = """{"id":7,"role":"assistant","content":"мы на связи","createdAt":"2026-08-14T10:00:00.000Z"}""")
        )

        showScreen()

        compose.awaitText("мы на связи")
        compose.scrollToText("мы на связи")
        compose.onNodeWithText("мы на связи", substring = true).assertIsDisplayed()
    }

    @Test
    fun отправка_добавляет_сообщение_и_стримит_ответ() {
        server.enqueue(register())
        server.enqueue(history())
        server.enqueue(
            sse(
                "event: meta\ndata: {\"conversationId\":3,\"mode\":\"ai\"}\n\n" +
                    "data: {\"choices\":[{\"delta\":{\"content\":\"Готово\"}}]}\n\n" +
                    "data: [DONE]\n\n"
            )
        )

        showScreen()
        compose.waitForIdle()

        compose.onNodeWithText(str(Res.string.meerbot_input_hint)).performTextInput("привет")
        compose.onNodeWithContentDescription(str(Res.string.meerbot_send)).performClick()

        compose.awaitText("Готово")
        // Реплика пользователя проверяется на СУЩЕСТВОВАНИЕ, а не на видимость: к этому
        // моменту экран уже прокручен к свежему ответу, и «привет» законно уехал за верхний
        // край. Требовать видимости обоих сразу — требовать того, чего продукт не обещает;
        // подкрутить ленту обратно тоже нельзя, автоскролл тут же вернёт её вниз.
        compose.onNodeWithText("привет").assertExists()
    }

    @Test
    fun обрыв_показывает_повтор_и_метку_недоставленного() {
        server.enqueue(register())
        server.enqueue(history())
        server.enqueue(
            sse("data: {\"choices\":[{\"delta\":{\"content\":\"x\"}}]}\n\n")
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
        )
        server.enqueue(history())

        showScreen()
        compose.waitForIdle()

        compose.onNodeWithText(str(Res.string.meerbot_input_hint)).performTextInput("привет")
        compose.onNodeWithContentDescription(str(Res.string.meerbot_send)).performClick()

        compose.awaitText(str(Res.string.meerbot_retry))
        compose.scrollToText(str(Res.string.meerbot_not_delivered))
        compose.onNodeWithText(str(Res.string.meerbot_not_delivered)).assertIsDisplayed()
    }

    @Test
    fun закрытый_диалог_блокирует_ввод() {
        server.enqueue(register())
        server.enqueue(history(mode = "closed"))

        showScreen()

        compose.awaitText(str(Res.string.meerbot_input_hint_closed))
        compose.onNodeWithContentDescription(str(Res.string.meerbot_send)).assertIsNotEnabled()
    }
}

/**
 * Дождаться появления текста: сеть здесь настоящая, ожидание по семантике надёжнее пауз.
 *
 * ВАЖНО: `awaitText` says «узел ЕСТЬ», а не «узел ВИДЕН». Экран автоскроллится к последнему
 * сообщению, поэтому проверяемая реплика к моменту проверки успевает уехать за верхний край —
 * `assertIsDisplayed()` без `performScrollTo()` падал примерно на каждом втором прогоне, и
 * каждый раз на разном тесте. В CI это не всплывало: инструментальные тесты там не гоняются.
 */
private fun ComposeContentTestRule.awaitText(text: String, timeoutMs: Long = 10_000) {
    waitUntil(timeoutMs) {
        onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
    }
}

/**
 * Подкрутить ленту к сообщению.
 *
 * Лента — `LazyColumn`, и `performScrollTo()` на её элементе не работает: за пределами
 * вьюпорта элемента просто нет в композиции. Скроллить обязан САМ список — отсюда
 * `performScrollToNode` на узле со скролл-действием.
 */
private fun ComposeContentTestRule.scrollToText(text: String) {
    onNode(hasScrollAction()).performScrollToNode(hasText(text, substring = true))
}
