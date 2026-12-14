package ru.meerbot.sdk.internal

import androidx.annotation.MainThread
import androidx.annotation.VisibleForTesting
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import ru.meerbot.sdk.network.ApiClient
import ru.meerbot.sdk.network.ClientPlatform
import ru.meerbot.sdk.network.IdentityCoordinator
import ru.meerbot.sdk.network.IdentityStatus
import ru.meerbot.sdk.network.MeerBotConfiguration
import ru.meerbot.sdk.MeerBotIncoming
import ru.meerbot.sdk.state.ChatController
import ru.meerbot.sdk.state.ReadTracker
import ru.meerbot.sdk.state.newIncomingFlow
import ru.meerbot.sdk.ui.NotConfiguredScreen
import java.util.UUID
import ru.meerbot.sdk.ui.ChatScreen as ChatScreenImpl

/**
 * Состояние и порядок операций SDK — общие для Android и desktop.
 *
 * Публичный `MeerBot` у каждой платформы свой (разные `configure`: `Context` на Android,
 * `MeerBotSecureStore` на desktop; пуши только на Android) и только переадресует сюда. Всё, что
 * решает «что значит этот вызов», — здесь, в одном экземпляре.
 *
 * Потоки: `configure`, `identify`, `reset` и `preconnect` можно звать с любого потока. Их
 * действие применяется на главном потоке строго в порядке вызова; с главного потока — сразу
 * (если очередь пуста), с фонового — асинхронно, к возврату из метода оно может быть ещё не
 * применено.
 */
internal object MeerBotCore {

    // Лениво: `Dispatchers.Main` требует главного потока платформы, а синглтон создаётся и в
    // JVM-тестах.
    private val scope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) }

    private val platformExecutor by lazy { mainThreadExecutor() }

    /**
     * Очередь вместо главного потока — только для JVM-тестов: так проверяется, что публичные
     * методы действительно идут через очередь, а не меняют состояние на потоке вызывающего.
     */
    @VisibleForTesting
    @Volatile
    internal var executorOverride: MainThreadSerialExecutor? = null

    /** Все изменения состояния SDK — через неё (см. [MainThreadSerialExecutor]). */
    private val mainThread: MainThreadSerialExecutor
        get() = executorOverride ?: platformExecutor

    private val earlyLogout: EarlyLogoutFile
        get() = earlyLogoutFile()

    // Пишутся только на главном потоке; @Volatile — для чтения с любого (`identityStatus()`,
    // `chatController()`, `handlePush`, запись выхода в `identify`).
    @Volatile
    private var storage: SdkStorage? = null

    @Volatile
    private var configuration: MeerBotConfiguration? = null

    @Volatile
    private var client: ApiClient? = null

    @Volatile
    private var controller: ChatController? = null

    @Volatile
    private var visitorUuid: String? = null

    /**
     * Счётчик непрочитанных и события новых входящих — ОДНИ на процесс: хост подписывается до
     * `configure` и не переподписывается после повторного `configure`/`reset()`. Пишут в них
     * трекеры прочитанного каждого контроллера.
     */
    private val unreadFlow = MutableStateFlow(0)
    private val incomingFlow = newIncomingFlow()

    val unreadCount: StateFlow<Int> = unreadFlow.asStateFlow()
    val incomingMessages: SharedFlow<MeerBotIncoming> = incomingFlow.asSharedFlow()

    /**
     * Обработчик нажатия кнопки-ссылки в сообщении (`MeerBot.onLinkTap`). `true` — приложение
     * обработало ссылку само; `false` или `null` — открывает система. Зовётся на главном потоке.
     */
    @Volatile
    var onLinkTap: ((String) -> Boolean)? = null

    /** Фоновый опрос (desktop). Только главный поток. */
    private var backgroundJob: Job? = null

    /** Пауза между тиками фонового опроса вместо `delay` — для тестов. */
    @VisibleForTesting
    @Volatile
    internal var backgroundIntervalOverrideMs: Long? = null

    /** Решает, что значит очередной `identify`: вход, свежий токен, смена человека, выход. */
    @Volatile
    private var identity: IdentityCoordinator? = null

    /** Токен идентичности, переданный до configure() — применим на первом рукопожатии. */
    @Volatile
    private var pendingIdentityToken: String? = null

    /**
     * Выход, запрошенный до configure() в этом процессе. Дублирует диск ([EarlyLogoutFile]): если
     * каталога до настройки нет (нет контекста приложения на Android, desktop всегда), в этом
     * процессе сигнал всё равно не потеряется.
     */
    @Volatile
    private var pendingLogout = false

    /** Отметки раннего выхода, записанные этим процессом до настройки. Только главный поток. */
    private val pendingEarlyMarks = ArrayList<EarlyLogoutFile.Mark>()

    /**
     * Отметки раннего выхода, уже применённые в этом процессе. Только главный поток: повторный
     * `configure`, прочитавший отметку до того, как первый её снял, не повторит выход поверх
     * пользователя, вошедшего между ними.
     */
    private val appliedEarlyMarkers = HashSet<String>()

    /** Как записан выход на потоке вызывающего `identify(null)`. */
    private sealed interface LogoutIntent {
        /** Флаг клиента на диске (SDK был настроен). */
        object InClient : LogoutIntent

        /** Отметка раннего выхода на диске (SDK не был настроен). */
        class Early(val mark: EarlyLogoutFile.Mark) : LogoutIntent

        /** Записать некуда: нет ни клиента, ни каталога отметок. */
        object NotPersisted : LogoutIntent
    }

    /**
     * Настроить SDK. Хранилище уже открыто вызывающим (на его потоке); сама настройка
     * применяется на главном — в общей очереди с `identify` и `reset`.
     *
     * @param earlyMarkers отметки раннего выхода, прочитанные с диска на потоке вызывающего.
     * @param installationPrefix префикс идентификатора установки (`and-` / `win-`): по нему в
     *   логах сервера видно платформу, а смена значения означала бы новую переписку с нуля.
     */
    fun configure(
        storage: SdkStorage,
        configuration: MeerBotConfiguration,
        httpClient: OkHttpClient,
        earlyMarkers: List<String>,
        platform: ClientPlatform,
        installationPrefix: String,
    ) {
        mainThread.execute {
            applyConfiguration(storage, configuration, httpClient, earlyMarkers, platform, installationPrefix)
        }
    }

    @MainThread
    private fun applyConfiguration(
        store: SdkStorage,
        configuration: MeerBotConfiguration,
        httpClient: OkHttpClient,
        earlyMarkers: List<String>,
        platform: ClientPlatform,
        installationPrefix: String,
    ) {
        // Повторный configure: прежний клиент делит с новым флаг выхода в том же хранилище, но не
        // счётчики. Ответ, пришедший ему позже, стёр бы флаг на диске, пока новый держит его
        // только в памяти, — и убитый процесс забыл бы выход. Прежний экран останавливается:
        // его поток и догон принадлежат заменённой сессии.
        client?.retire()
        controller?.stop()
        controller?.retireReceipts()
        storage = store
        val uuid = getOrCreate(store, SdkStorage.KEY_VISITOR_UUID) { UUID.randomUUID().toString() }
        // Идентификатор установки уходит в `deviceToken` рукопожатия и определяет, чей это
        // тред. Он стабилен и не подменяется пуш-токеном: смена значения означала бы для
        // пользователя новую переписку с нуля.
        val installation = getOrCreate(store, SdkStorage.KEY_INSTALLATION_ID) { installationPrefix + UUID.randomUUID() }
        val apiClient = ApiClient(
            configuration,
            uuid,
            installation,
            httpClient,
            store.logoutFlag,
            // Счётчик смен identity — в том же хранилище: `reset()` чистит его вместе с установкой.
            store.identitySeq,
            platform,
        )
        // Новая лента пуста: счётчик прежнего контроллера к ней не относится, его пересчитает
        // первая же влитая страница (отметки прочитанного — в хранилище).
        unreadFlow.value = 0
        val tracker = ReadTracker(StorageReadMarkers(store), unreadFlow, incomingFlow)
        val chat = ChatController(apiClient, scope, tracker, store)
        val coordinator = IdentityCoordinator(
            client = apiClient,
            installationId = installation,
            subjects = store.subjectHash,
            // Контроллер сбрасывает и отметки прочитанного: они принадлежали прежнему человеку.
            resetFeed = chat::resetForIdentityChange,
        )

        this.configuration = configuration
        this.visitorUuid = uuid
        this.client = apiClient
        this.controller = chat
        this.identity = coordinator

        // Рукопожатие здесь СОЗНАТЕЛЬНО не делаем: `/mobile/register` заводит строку
        // устройства, и вызов на старте приложения записал бы «устройство» каждому, кто чат
        // ни разу не открыл, — это перекосило бы аналитику владельца и его лимиты.
        // Кому нужен прогрев — preconnect().

        // Выход до configure — в этом процессе или в прошлом — применяется раньше токена:
        // `identify(null)`, затем `identify(B)` до настройки дают одно рукопожатие с `logout`
        // и токеном B, как и после неё.
        val early = earlyMarkers.filterNot { it in appliedEarlyMarkers }
        if (pendingLogout || early.isNotEmpty()) {
            // Флаг клиента — на диск синхронно ДО снятия ранней отметки: процесс, убитый между
            // ними, иначе забыл бы выход. Запись редкая — только когда выход до настройки был.
            apiClient.persistLogoutIntent()
            coordinator.apply(null)
            pendingLogout = false
            // Снимаются только прочитанные отметки: записанные позже (другим процессом) остаются.
            early.forEach {
                appliedEarlyMarkers += it
                earlyLogout.clear(it)
            }
            pendingEarlyMarks.forEach {
                appliedEarlyMarkers += it.marker
                earlyLogout.clear(it.marker)
            }
            pendingEarlyMarks.clear()
        }
        pendingIdentityToken?.let { token ->
            pendingIdentityToken = null
            coordinator.apply(token)
        }
    }

    /** Экран чата; до `configure(...)` — явное сообщение об ошибке, а не пустота. */
    @Composable
    fun ChatScreen(
        modifier: Modifier,
        title: String?,
        primaryColor: Color?,
        onClose: (() -> Unit)?,
        showHeader: Boolean,
    ) {
        // Контроллер читается на каждой композиции: повторный configure(...) (например,
        // смена ключа) должен подхватываться сразу, а не после перезапуска процесса.
        val current = controller
        if (current == null) {
            NotConfiguredScreen(modifier)
        } else {
            ChatScreenImpl(
                controller = current,
                modifier = modifier,
                title = title,
                primaryColor = primaryColor,
                onClose = onClose,
                showHeader = showHeader,
            )
        }
    }

    fun chatController(): ChatController? = controller

    fun preconnect() {
        mainThread.execute { controller?.start() }
    }

    /** Дожидается применения identity в общей очереди. Не открывает чат и не отмечает прочитанным. */
    suspend fun registerIdentity(token: String): IdentityStatus {
        require(token.isNotBlank())
        val active = kotlinx.coroutines.suspendCancellableCoroutine<ApiClient> { continuation ->
            mainThread.execute {
                if (!continuation.isActive) return@execute
                continuation.resumeWith(runCatching {
                    val configured = client ?: throw ru.meerbot.sdk.network.MeerBotError.NotConfigured
                    applyIdentity(token, null)
                    configured
                })
            }
        }
        return active.registeredIdentity(token)
    }

    fun identify(token: String?) {
        val intent = if (token == null) persistLogoutIntent() else null
        mainThread.execute { applyIdentity(token, intent) }
    }

    /**
     * Выход — на диск на потоке вызывающего, ДО постановки в очередь: вызов с фонового потока
     * иначе ложился бы на диск только после прохода очереди главного потока, и процесс, убитый в
     * этом окне, забыл бы выход.
     */
    private fun persistLogoutIntent(): LogoutIntent {
        client?.let {
            it.persistLogoutIntent()
            return LogoutIntent.InClient
        }
        val mark = earlyLogout.mark() ?: return LogoutIntent.NotPersisted
        return LogoutIntent.Early(mark)
    }

    @MainThread
    private fun applyIdentity(token: String?, intent: LogoutIntent?) {
        val coordinator = identity
        if (coordinator == null) {
            if (token == null) {
                pendingLogout = true
                // Отметку могла снять `reset()`, прошедшая в очереди раньше, либо на момент
                // вызова SDK был настроен и выход лёг во флаг клиента, которого уже нет.
                val mark = (intent as? LogoutIntent.Early)?.mark?.takeIf { earlyLogout.isIntact(it) }
                    ?: earlyLogout.mark()
                if (mark != null) {
                    pendingEarlyMarks += mark
                } else {
                    SdkLog.warn("logout_not_persisted: выход до configure() без каталога отметок останется только в памяти процесса")
                }
            }
            pendingIdentityToken = token
            return
        }
        if (token != null) {
            coordinator.apply(token)
            return
        }
        // Настройка применилась между вызовом и этой строкой: выход лёг ранней отметкой (или
        // никуда). Флаг клиента — на диск синхронно, и только затем отметка снимается.
        if (intent !is LogoutIntent.InClient) client?.persistLogoutIntent()
        coordinator.apply(null)
        (intent as? LogoutIntent.Early)?.let {
            appliedEarlyMarkers += it.mark.marker
            earlyLogout.clear(it.mark.marker)
        }
    }

    /** Токен, ждущий настройки, — для JVM-тестов порядка вызовов. */
    @VisibleForTesting
    internal val pendingIdentityTokenForTests: String?
        get() = pendingIdentityToken

    fun identityStatus(): IdentityStatus = client?.identityStatus ?: IdentityStatus.NotProvided

    fun refresh() {
        controller?.refresh()
    }

    /** Пуш «менеджер ответил» (Android): `true` — пуш наш и лента уже догоняется. */
    fun handlePush(data: Map<String, String>): Boolean {
        val conversationId = data["conversationId"]?.toLongOrNull() ?: return false
        val chatController = controller ?: return false
        // id запоминается, чтобы хост мог сверить его с открытым экраном и не показывать
        // баннер о сообщении, которое человек видит прямо перед собой.
        client?.rememberConversationId(conversationId)
        chatController.refresh()
        return true
    }

    fun reset() {
        mainThread.execute { applyReset() }
    }

    /**
     * Фоновый опрос (desktop): тик сразу, затем раз в [intervalSeconds] (не чаще
     * [MIN_BACKGROUND_INTERVAL_SECONDS]). Повторный вызов перезапускает опрос с новым интервалом.
     * Сам тик в сеть не ходит без переписки и при открытом экране — см. [backgroundTick].
     */
    fun startBackgroundRefresh(intervalSeconds: Int) {
        val intervalMs = backgroundIntervalMs(intervalSeconds)
        mainThread.execute {
            backgroundJob?.cancel()
            backgroundJob = scope.launch {
                runBackgroundRefresh(backgroundIntervalOverrideMs ?: intervalMs, tick = ::backgroundTick)
            }
        }
    }

    fun stopBackgroundRefresh() {
        mainThread.execute {
            backgroundJob?.cancel()
            backgroundJob = null
        }
    }

    /**
     * Один тик фонового опроса — тот же путь, что `refresh()`. Без запросов вовсе, если SDK не
     * настроен, переписки у установки нет или экран чата открыт (он догоняет ленту сам).
     *
     * @return ошибка догона (в лог); `null` — догнали или пропустили.
     */
    internal suspend fun backgroundTick(): Throwable? {
        val chat = controller
        val skip = when {
            chat == null -> "not_configured"
            chat.isScreenVisible -> "screen_visible"
            !chat.hasConversation() -> "no_conversation"
            else -> null
        }
        // В лог — только смена решения и смена счётчика, а не каждый тик: по этим строкам хост
        // разбирает «ответ поддержки пришёл, а уведомления не было».
        if (skip != lastBackgroundSkip) {
            lastBackgroundSkip = skip
            SdkLog.info("background_refresh: ${skip?.let { "skipped=$it" } ?: "active"}")
        }
        if (chat == null || skip != null) return null
        val error = chat.refreshNow(silent = true)
        val unread = unreadFlow.value
        if (error == null && unread != lastBackgroundUnread) {
            lastBackgroundUnread = unread
            SdkLog.info("background_refresh: unread=$unread")
        }
        return error
    }

    private var lastBackgroundSkip: String? = "initial"
    private var lastBackgroundUnread: Int = -1

    @MainThread
    private fun applyReset() {
        // Ответ, пришедший сброшенному клиенту, не должен трогать флаг выхода следующей настройки.
        client?.retire()
        controller?.stop()
        controller?.retireReceipts()
        controller?.store?.resetForLogout()
        unreadFlow.value = 0
        client = null
        controller = null
        identity = null
        configuration = null
        visitorUuid = null
        pendingIdentityToken = null
        pendingLogout = false
        pendingEarlyMarks.clear()
        storage?.clear()
        earlyLogout.clearAll()
    }

    /**
     * Прочитать сохранённое значение или создать новое. `visitorUuid` сервер валидирует
     * ровно по длине 36, поэтому мусор из старых версий отбрасывается.
     */
    private fun getOrCreate(store: SdkStorage, key: String, create: () -> String): String {
        val existing = store.getString(key)
        if (!existing.isNullOrEmpty() &&
            (key != SdkStorage.KEY_VISITOR_UUID || existing.length == 36)
        ) {
            return existing
        }
        val fresh = create()
        store.putString(key, fresh)
        return fresh
    }
}

/**
 * Каталог отметок раннего выхода платформы — один экземпляр на процесс. Android — файлы в
 * `noBackupFilesDir` (контекст из `androidx.startup`), desktop — каталога нет.
 */
internal expect fun earlyLogoutFile(): EarlyLogoutFile
