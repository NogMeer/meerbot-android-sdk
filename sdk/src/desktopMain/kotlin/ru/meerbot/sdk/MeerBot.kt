package ru.meerbot.sdk

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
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
 * - пушей нет: `handlePush` в desktop-варианте отсутствует. Новые ответы при закрытом экране —
 *   фоновый опрос [startBackgroundRefresh] (или разовый [refresh]) и [incomingMessages] /
 *   [unreadCount]; открытый экран догоняет ленту сам;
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

    /**
     * Непрочитанные ответы поддержки: входящие (оператор или ассистент) новее последнего
     * прочитанного. Прочитанным считается входящее, которое было в ленте, пока экран чата открыт и
     * виден; открытие экрана обнуляет счётчик. Отметка хранится в хранилище SDK и переживает
     * перезапуск, счётчик пересчитывается по загруженной ленте (до неё — 0). Если непрочитанных
     * больше, чем SDK догружает при старте ленты (хвост + 3 страницы по 20), значение — нижняя
     * граница. Один поток на процесс: подписываться можно до `configure`.
     */
    val unreadCount: StateFlow<Int> get() = MeerBotCore.unreadCount

    /**
     * Новые входящие, пришедшие, пока экран чата ЗАКРЫТ (или приложение в фоне), — для своего
     * уведомления хоста. Каждое сообщение — ровно один раз: повторный догон и перезапуск его не
     * повторят (SDK помнит последнее увиденное). При открытом и видимом экране событий нет — человек
     * видит ответ сам. Без буфера повтора (replay = 0): события до подписки не доставляются.
     * Первая лента после установки, обновления SDK или смены пользователя принимается за точку
     * отсчёта — уже лежавшие в ней сообщения новыми не считаются.
     */
    val incomingMessages: SharedFlow<MeerBotIncoming> get() = MeerBotCore.incomingMessages

    /**
     * Нажатие кнопки-ссылки в сообщении (кнопки приходят с рассылкой вашего бэкенда,
     * `POST /api/v1/mobile/outbound`). Получает URL как есть (`https://…` или `myapp://…`).
     * Вернули `true` — ссылку обработало приложение; `false` или обработчик не задан — SDK
     * открывает её системой. Зовётся на главном потоке.
     */
    var onLinkTap: ((String) -> Boolean)?
        get() = MeerBotCore.onLinkTap
        set(value) { MeerBotCore.onLinkTap = value }

    /** Что сервер сделал с identity на последнем рукопожатии. */
    fun identityStatus(): IdentityStatus = MeerBotCore.identityStatus()

    /**
     * Привести ленту к серверной при закрытом экране. Если сессии в этом процессе ещё нет, а у
     * установки уже есть переписка, — рукопожатие и история; без переписки — ни одного запроса.
     */
    fun refresh() {
        MeerBotCore.refresh()
    }

    /**
     * Фоновый опрос новых ответов поддержки — замена пушей на desktop. Тик сразу, затем раз в
     * [intervalSeconds] секунд (не чаще раза в 30 с). Каждый тик — тот же путь, что [refresh], и
     * только если SDK настроен, у установки уже есть переписка и экран чата не открыт (открытый
     * догоняет ленту сам); без переписки — ни одного сетевого запроса. Новые ответы приходят в
     * [incomingMessages] и [unreadCount]. Сбой сети пишется в лог (`java.util.logging`, логгер
     * `MeerBot`), следующая попытка — по расписанию, после серии сбоев пауза растёт вдвое (до
     * 15 минут). Повторный вызов перезапускает опрос с новым интервалом; `configure`/`reset` его не
     * останавливают — только [stopBackgroundRefresh].
     */
    @JvmOverloads
    fun startBackgroundRefresh(intervalSeconds: Int = 120) {
        MeerBotCore.startBackgroundRefresh(intervalSeconds)
    }

    /** Остановить фоновый опрос. Запрос в полёте долетит, но его результат ленту не тронет. */
    fun stopBackgroundRefresh() {
        MeerBotCore.stopBackgroundRefresh()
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
