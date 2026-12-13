package ru.meerbot.sdk

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import okhttp3.OkHttpClient
import ru.meerbot.sdk.internal.EarlyLogout
import ru.meerbot.sdk.internal.MeerBotCore
import ru.meerbot.sdk.internal.SDK_VERSION
import ru.meerbot.sdk.internal.SdkLog
import ru.meerbot.sdk.internal.SdkStorage
import ru.meerbot.sdk.network.ApiClient
import ru.meerbot.sdk.network.IdentitySeqStore
import ru.meerbot.sdk.network.IdentityStatus
import ru.meerbot.sdk.network.LogoutFlagStore
import ru.meerbot.sdk.network.MeerBotConfiguration
import ru.meerbot.sdk.network.PrefsIdentitySeqStore
import ru.meerbot.sdk.network.PrefsLogoutFlagStore
import ru.meerbot.sdk.network.PrefsSubjectHashStore
import ru.meerbot.sdk.network.SubjectHashStore
import ru.meerbot.sdk.network.androidClientPlatform
import ru.meerbot.sdk.state.ChatController

/**
 * Публичная точка входа Android SDK.
 *
 * Минимальная интеграция:
 * ```
 * MeerBot.configure(context, apiKey = "pk_live_…")   // старт приложения
 * MeerBot.ChatScreen()                               // Compose-экран чата
 * MeerBot.identify(token)                            // если пользователь вошёл
 * ```
 *
 * SDK работает с каналом `mobile_app`: один ключ, свои эндпоинты, свой тред на устройство
 * (docs/mobile-sdk/android.md). Логика общая с desktop-вариантом (`MeerBotCore`), этот объект —
 * Android-фасад: `Context`, зашифрованные prefs, пуши.
 *
 * Потоки: `configure`, `identify`, `reset` и `preconnect` можно звать с любого потока. Их
 * действие применяется на главном потоке строго в порядке вызова; с главного потока — сразу
 * (если очередь пуста), с фонового — асинхронно, к возврату из метода оно может быть ещё не
 * применено.
 */
object MeerBot {

    const val API_BASE_URL: String = MeerBotConfiguration.DEFAULT_BASE_URL

    /** Версия SDK. Единственный источник — `SDK_VERSION` в gradle.properties. */
    const val VERSION: String = SDK_VERSION

    private const val PREF_NAME = "meerbot_sdk"
    private const val PREF_NAME_ENCRYPTED = "meerbot_sdk_secure"

    /**
     * Настроить SDK.
     *
     * @param apiKey `pk_live_*` мобильного приложения из кабинета: Бот → Каналы →
     *   Мобильные приложения. Ключ ровно один; ключ веб-виджета здесь не подойдёт —
     *   чат канала отвергнет его токен как `channel_mismatch`.
     * @param baseUrl адрес платформы (для стенда).
     */
    @JvmOverloads
    fun configure(
        context: Context,
        apiKey: String,
        baseUrl: String = API_BASE_URL,
    ) {
        configure(context, MeerBotConfiguration(apiKey = apiKey, baseUrl = baseUrl))
    }

    /**
     * Настройка целиком объектом конфигурации (тесты и хост-приложения со своим OkHttp).
     *
     * Хранилище (Keystore, диск) открывается на потоке вызывающего, сама настройка
     * применяется на главном — в общей очереди с `identify` и `reset`.
     */
    @JvmOverloads
    fun configure(
        context: Context,
        configuration: MeerBotConfiguration,
        httpClient: OkHttpClient = ApiClient.defaultHttpClient(),
    ) {
        val appContext = context.applicationContext
        val store = PrefsSdkStorage(openPrefs(appContext))
        // Инициализатор уже дал контекст при старте процесса; здесь — для хоста, отключившего его.
        EarlyLogout.attach(appContext)
        // Выход до настройки — из прошлого запуска или другого процесса. Читается здесь, с диска.
        val earlyMarkers = EarlyLogout.file.read()
        MeerBotCore.configure(
            storage = store,
            configuration = configuration,
            httpClient = httpClient,
            earlyMarkers = earlyMarkers,
            platform = androidClientPlatform(appContext),
            installationPrefix = INSTALLATION_PREFIX,
        )
    }

    /**
     * Compose-экран чата. До `configure(...)` показывает явное сообщение об ошибке, а не пустоту.
     */
    @Composable
    fun ChatScreen(
        modifier: Modifier = Modifier,
        // null — заголовок берётся из ресурсов SDK и следует локали устройства.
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
     * Передать подписанный токен идентичности (verified identity) или сообщить о выходе.
     *
     * Токен выпускает БЭКЕНД интегратора секретом мобильного приложения (кабинет → Каналы →
     * Мобильные приложения). Пока он не передан, посетитель анонимен: инструменты с доступом
     * к данным клиента ему недоступны.
     *
     * Что делает вызов, решает `sub` токена в сравнении с последним применённым на этой
     * установке. SDK хранит его хеш, поэтому сравнение переживает перезапуск приложения:
     * - **тот же пользователь** (`sub` читается и совпал; свежий токен на очередной вход в чат) —
     *   токен уходит в следующее рукопожатие, лента не трогается;
     * - **любой другой токен** — другой `sub`, первый вход, вход после выхода, прежний `sub`
     *   неизвестен (вход был на SDK 0.2.8 и старше) или `sub` нового не читается — это выход
     *   плюс вход: следующее рукопожатие несёт `logout: true` и новый токен, диалог, курсор и
     *   статус identity прежнего сбрасываются, лента очищается. Новый человек не увидит тред
     *   прежнего, даже если его токен сервер не примет (просрочен, исчерпан лимит). Тот же
     *   человек, вошедший заново, тред не теряет: сервер сохраняет связь для того же `sub`;
     * - **`null`** — НАСТОЯЩИЙ выход пользователя из аккаунта, и звать его нужно только тогда,
     *   а не «на всякий случай» при пустом токене. С 0.2.9 выход отвязывает устройство на
     *   сервере при следующем подключении: прежний тред остаётся за прежним пользователем,
     *   новый начинается пустым, а локальная лента очищается сразу. Без выхода сервер держит
     *   связь устройства с последним вошедшим пользователем. Сервер, не знающий выхода, сигнал
     *   игнорирует — тогда связь сохраняется, как у SDK 0.2.8 и старше.
     *
     * Потоки: звать можно с любого. Вызовы применяются на главном потоке строго в порядке
     * вызова (вместе с `configure`, `reset`, `preconnect`): `identify(null)` и следом
     * `identify(B)` с фонового потока придут именно так. С фонового потока действие
     * асинхронно — к возврату из метода оно может быть ещё не применено.
     *
     * Выход пишется на диск синхронно, ещё на потоке вызывающего (одна короткая запись на
     * выход), и переживает убийство процесса сразу после вызова. С главного потока это
     * синхронная запись на диск (`commit()`, StrictMode `DiskWrite`) — сознательно: отложенная
     * запись теряла бы выход при убийстве процесса. До `configure(...)` вызов
     * запоминается и применяется при настройке; выход и тогда на диске (контекст приложения SDK
     * получает при старте процесса через `androidx.startup`) и переживает перезапуск, даже если
     * `configure` в этом процессе так и не позовут. Если хост отключил инициализатор SDK, выход
     * до `configure` живёт только в памяти процесса. Так же — в процессе, отличном от
     * основного (`android:process=":remote"`): провайдер `androidx.startup` там не создаётся, и
     * до первого `configure` в этом процессе контекста у SDK нет.
     */
    fun identify(token: String?) {
        MeerBotCore.identify(token)
    }

    /** Зарегистрировать пользователя для рассылок без открытия чата. Проверяйте IdentityStatus.Verified. */
    suspend fun registerIdentity(token: String): IdentityStatus = MeerBotCore.registerIdentity(token)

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
     * Привести ленту к серверной.
     *
     * С 0.2.4 звать это на возврате приложения из фона НЕ нужно: пока экран чата открыт, он
     * догоняет ленту сам, а уход в фон и возврат обрабатывает контроллер. Метод остаётся для
     * сценария, где экран ЗАКРЫТ: бэкенд интегратора получил вебхук `manager_reply`, разбудил
     * приложение пушем, и хост хочет, чтобы к моменту открытия чата лента была свежей.
     *
     * С 0.6.0 работает и в процессе, где чат ещё не открывали (процесс поднят пушем): если у
     * установки уже есть переписка, SDK сам делает рукопожатие и читает историю; без переписки —
     * ни одного запроса. Новые ответы при закрытом экране приходят в [incomingMessages] и
     * [unreadCount].
     *
     * Своей отправки пушей у платформы нет: ответ менеджера уходит вебхуком на бэкенд
     * интегратора, и он же адресует пуш своему пользователю (по `external_user_id`).
     */
    fun refresh() {
        MeerBotCore.refresh()
    }

    /**
     * Обработать пуш «менеджер ответил». `true` — пуш наш и лента уже догоняется.
     *
     * Полезная нагрузка — `remoteMessage.data` с ключом `conversationId` (его кладёт бэкенд
     * интегратора из поля `conversation_id` вебхука). Паритет с iOS `handlePush(_:)`.
     *
     * FCM-токен SDK по-прежнему не принимает: пуши отправляет интегратор, и лишний метод
     * означал бы хранилище строки, которое никуда не ведёт.
     */
    @JvmStatic
    fun handlePush(data: Map<String, String>): Boolean {
        return MeerBotCore.handlePush(data)
    }

    /**
     * Сбросить состояние SDK (GDPR Art. 17 на стороне клиента): идентификатор установки,
     * визитор, лента, токены и неотправленный выход. Серверные данные мобильного канала
     * удаляются по обращению в поддержку — своего эндпоинта у канала пока нет.
     *
     * ⚠️ После сброса устройство для сервера новое: прежняя переписка останется на старом
     * идентификаторе установки и в приложении больше не покажется.
     */
    fun reset() {
        MeerBotCore.reset()
    }

    // ─── Внутреннее ───────────────────────────────────────────────────────────────────────

    /**
     * Зашифрованные prefs с миграцией из старых открытых.
     *
     * Если Keystore недоступен (встречается на прошивках без рабочего StrongBox), падать
     * нельзя — чат важнее шифрования псевдонимного идентификатора; откатываемся на обычные
     * prefs и говорим об этом в лог.
     */
    private fun openPrefs(context: Context): SharedPreferences {
        val plain = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val encrypted = runCatching {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                context,
                PREF_NAME_ENCRYPTED,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            )
        }.getOrElse {
            SdkLog.warn("EncryptedSharedPreferences недоступны, используем обычные", it)
            return plain
        }

        val key = SdkStorage.KEY_VISITOR_UUID
        val legacyUuid = plain.getString(key, null)
        if (legacyUuid != null && encrypted.getString(key, null) == null) {
            encrypted.edit().putString(key, legacyUuid).apply()
            plain.edit().remove(key).apply()
        }
        return encrypted
    }

    /** Префикс идентификатора установки Android: `and-<uuid>`. */
    private const val INSTALLATION_PREFIX = "and-"
}

/** Хранилище SDK поверх `SharedPreferences` (зашифрованных, если Keystore доступен). */
internal class PrefsSdkStorage(private val prefs: SharedPreferences) : SdkStorage {
    override fun getString(key: String): String? = prefs.getString(key, null)

    override fun putString(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }

    override fun remove(key: String) {
        prefs.edit().remove(key).apply()
    }

    override fun clear() {
        prefs.edit().clear().apply()
    }

    override val logoutFlag: LogoutFlagStore = PrefsLogoutFlagStore(prefs)
    override val identitySeq: IdentitySeqStore = PrefsIdentitySeqStore(prefs)
    override val subjectHash: SubjectHashStore = PrefsSubjectHashStore(prefs)
}
