package ru.meerbot.sdk

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import okhttp3.OkHttpClient
import ru.meerbot.sdk.internal.MeerBotCore
import ru.meerbot.sdk.internal.SDK_VERSION
import ru.meerbot.sdk.internal.SecureStoreSdkStorage
import ru.meerbot.sdk.network.ApiClient
import ru.meerbot.sdk.network.IdentityStatus
import ru.meerbot.sdk.network.MeerBotConfiguration
import ru.meerbot.sdk.network.desktopClientPlatform
import ru.meerbot.sdk.state.ChatController

/**
 * Публичная точка входа SDK на desktop (Windows, Compose Multiplatform).
 *
 * Минимальная интеграция:
 * ```
 * MeerBot.configure(apiKey = "pk_live_…", secureStore = store, appInfo = MeerBotAppInfo("1.4.2"))
 * MeerBot.ChatScreen()                               // Compose-экран чата (тот же, что на Android)
 * MeerBot.identify(token)                            // если пользователь вошёл
 * ```
 *
 * Отличия от Android:
 * - хранилище секретов даёт хост ([MeerBotSecureStore]) — SDK не лезет в DPAPI/Keychain сам;
 * - версию приложения даёт хост ([MeerBotAppInfo]) — манифеста у JVM-приложения нет;
 * - рукопожатие идёт с `platform = "windows"`, идентификатор установки — `win-<uuid>`;
 * - пушей нет: `handlePush` в desktop-варианте отсутствует. Догнать ленту при закрытом экране —
 *   [refresh]; открытый экран догоняет её сам;
 * - выход до `configure` живёт только в памяти процесса (хранилище появляется в `configure`).
 *
 * Потоки: `configure`, `identify`, `reset` и `preconnect` можно звать с любого потока. Их
 * действие применяется на главном потоке (поток событий Swing, на нём же живёт Compose) строго в
 * порядке вызова; с главного — сразу (если очередь пуста), с фонового — асинхронно.
 */
object MeerBot {

    const val API_BASE_URL: String = MeerBotConfiguration.DEFAULT_BASE_URL

    /** Версия SDK. Единственный источник — `SDK_VERSION` в gradle.properties. */
    const val VERSION: String = SDK_VERSION

    /** Префикс идентификатора установки desktop: `win-<uuid>`. */
    private const val INSTALLATION_PREFIX = "win-"

    /**
     * Настроить SDK. Сети не трогает: первое рукопожатие — при показе экрана или [preconnect].
     *
     * @param apiKey `pk_live_*` мобильного приложения из кабинета: Бот → Каналы →
     *   Мобильные приложения.
     * @param secureStore хранилище секретов хоста (см. контракт [MeerBotSecureStore]).
     * @param appInfo версия хост-приложения для device-контекста.
     * @param baseUrl адрес платформы (для стенда).
     */
    @JvmOverloads
    fun configure(
        apiKey: String,
        secureStore: MeerBotSecureStore,
        appInfo: MeerBotAppInfo,
        baseUrl: String = API_BASE_URL,
    ) {
        configure(
            MeerBotConfiguration(
                apiKey = apiKey,
                baseUrl = baseUrl,
                appVersion = appInfo.version,
                appBuild = appInfo.build,
            ),
            secureStore,
        )
    }

    /**
     * Настройка целиком объектом конфигурации (тесты и хосты со своим OkHttp). Версию
     * приложения здесь передают полями [MeerBotConfiguration.appVersion]/`appBuild`.
     *
     * Хранилище читается на потоке вызывающего, сама настройка применяется на главном — в общей
     * очереди с `identify` и `reset`.
     */
    @JvmOverloads
    fun configure(
        configuration: MeerBotConfiguration,
        secureStore: MeerBotSecureStore,
        httpClient: OkHttpClient = ApiClient.defaultHttpClient(),
    ) {
        MeerBotCore.configure(
            storage = SecureStoreSdkStorage(secureStore),
            configuration = configuration,
            httpClient = httpClient,
            earlyMarkers = emptyList(),
            platform = desktopClientPlatform(),
            installationPrefix = INSTALLATION_PREFIX,
        )
    }

    /**
     * Compose-экран чата — тот же, что на Android. До `configure(...)` показывает явное
     * сообщение об ошибке, а не пустоту. Скрепка открывает системный выбор файла
     * (`java.awt.FileDialog`) — только по нажатию, ничего у пользователя не спрашивая заранее.
     */
    @Composable
    fun ChatScreen(
        modifier: Modifier = Modifier,
        // null — заголовок берётся из ресурсов SDK и следует локали JVM.
        title: String? = null,
        primaryColor: Color? = null,
        onClose: (() -> Unit)? = null,
        // false — хост показывает чат вкладкой и рисует заголовок сам.
        showHeader: Boolean = true,
    ) {
        MeerBotCore.ChatScreen(modifier, title, primaryColor, onClose, showHeader)
    }

    /**
     * Контроллер чата — для приложений, которые рисуют свой UI поверх нашего состояния.
     * Его методы управления (`start`, `stop`, `send`, …) — только с главного потока.
     */
    fun chatController(): ChatController? = MeerBotCore.chatController()

    /**
     * Открыть сессию заранее, чтобы первый экран чата открылся без сетевой паузы. Побочный
     * эффект — визитор появится в аналитике владельца, даже если чат так и не откроют.
     */
    fun preconnect() {
        MeerBotCore.preconnect()
    }

    /**
     * Передать подписанный токен идентичности (verified identity) или сообщить о выходе
     * (`null` — НАСТОЯЩИЙ выход пользователя). Семантика та же, что на Android
     * (docs/mobile-sdk/api-reference.md): другой `sub` — выход плюс вход, лента очищается.
     *
     * Выход пишется в [MeerBotSecureStore] синхронно, на потоке вызывающего. До `configure`
     * он живёт только в памяти процесса и применяется первым `configure`.
     */
    fun identify(token: String?) {
        MeerBotCore.identify(token)
    }

    /** Что сервер сделал с identity на последнем рукопожатии. */
    fun identityStatus(): IdentityStatus = MeerBotCore.identityStatus()

    /** Привести ленту к серверной (экран закрыт, а хост знает, что пришёл ответ). */
    fun refresh() {
        MeerBotCore.refresh()
    }

    /**
     * Сбросить состояние SDK: идентификатор установки, визитор, лента, токены и неотправленный
     * выход. Из [MeerBotSecureStore] удаляются только ключи SDK (`meerbot_*`).
     *
     * ⚠️ После сброса устройство для сервера новое: прежняя переписка останется на старом
     * идентификаторе установки и в приложении больше не покажется.
     */
    fun reset() {
        MeerBotCore.reset()
    }
}
