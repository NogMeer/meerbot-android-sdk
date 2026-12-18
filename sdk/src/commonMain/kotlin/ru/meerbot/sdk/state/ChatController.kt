package ru.meerbot.sdk.state

import androidx.annotation.MainThread
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import ru.meerbot.sdk.network.ApiClient
import ru.meerbot.sdk.network.ChatStreamEvent
import ru.meerbot.sdk.network.HistoryMessage
import ru.meerbot.sdk.network.HistoryPage
import ru.meerbot.sdk.network.MeerBotError
import ru.meerbot.sdk.network.REACTION_LIMIT
import ru.meerbot.sdk.internal.SdkLog
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * Связка «сеть ↔ состояние экрана».
 *
 * Здесь живут все решения о поведении на границе сети: что делать при обрыве, когда догонять
 * историю, что показывать пользователю. Экран остаётся тонким.
 *
 * Класс намеренно не ViewModel: он живёт в [ru.meerbot.sdk.MeerBot] столько же, сколько
 * сессия SDK, и поэтому переживает и поворот экрана, и пересоздание активити — открытый
 * SSE-поток не рвётся. ViewModel здесь была бы лишней ступенью, которая к тому же
 * застревала бы на старом контроллере после повторного `configure(...)`.
 *
 * Потоки: методы управления — только с главного потока, а `scope` обязан диспетчеризовать на
 * него же (у `MeerBot` — `Dispatchers.Main.immediate`). Задачи и флаги экрана — обычные поля:
 * `stop()` с чужого потока гонялся бы со `start()` экрана (двойной старт, потерянный
 * `streamJob`, и поток прежнего пользователя писал бы в очищенную ленту).
 */
class ChatController internal constructor(
    private val client: ApiClient,
    private val scope: CoroutineScope,
    /** Прочитанное и события новых входящих; у `MeerBot` — с отметками в хранилище установки. */
    internal val readTracker: ReadTracker,
    storage: ru.meerbot.sdk.internal.SdkStorage? = null,
) {

    /** Контроллер для своего UI хоста: отметки прочитанного живут в памяти процесса. */
    constructor(client: ApiClient, scope: CoroutineScope) : this(client, scope, ReadTracker(InMemoryReadMarkers()))

    val store = ChatStore()
    private val receipts = ReceiptTracker(client, scope, storage, readTracker) { ++syncVersion }
    val readState: StateFlow<ChatReceipts?> get() = receipts.state

    @MainThread
    fun markVisibleRead(conversationId: Long, ids: Set<Long>) {
        if (!isScreenVisible) return
        receipts.enqueue(conversationId, store.messages.mapNotNull { row ->
            row.serverId?.takeIf { it in ids && row.canReceiveReceipt }
        }.toSet())
    }

    internal fun retireReceipts() = receipts.reset(clear = false)

    /** Для хоста с проверенной identity: получить счётчик и при первом запуске без локальной ленты. */
    @MainThread
    fun refreshReceipts() {
        if (store.state.value.ready) refresh()
        else if (startJob?.isActive != true) {
            latestFirst = true
            startJob = launchSession(silent = true)
        }
    }
    val state: StateFlow<ChatState> get() = store.state

    private var streamJob: Job? = null
    private var startJob: Job? = null
    private var olderJob: Job? = null
    private var latestFirst = false
    private var pollJob: Job? = null
    /** Экран чата на виду. Догон крутится ТОЛЬКО когда экран открыт и сессия готова. */
    private var screenVisible = false

    /**
     * Приложение ушло в фон при открытом экране ([onEnterBackground]): ленту никто не видит, и
     * новые входящие — непрочитанные, с событием для хоста.
     */
    private var inBackground = false

    /** Экран открыт и виден: входящие в ленте прочитаны, событий о них нет. */
    internal val isScreenVisible: Boolean get() = screenVisible && !inBackground

    /** Ошибка рукопожатия/истории последнего старта — для лога фонового опроса. */
    @Volatile
    private var sessionError: Throwable? = null

    /**
     * Фоновый догон остановлен: сессия не восстанавливается (`device_not_found` и `jwt_*` после
     * уже сделанного переподключения). Без остановки каждый тик — рукопожатие и две истории,
     * вечно и молча. Снимается повторным открытием экрана или удачным догоном по явному
     * действию (отправка, `refresh()`). Возврат из фона действием пользователя в чате не
     * считается и остановленный догон не будит (паритет с iOS).
     */
    private var catchUpSuspended = false

    /**
     * Эпоха identity: растёт на каждой смене пользователя. Запрос ленты, отправленный в
     * прежней эпохе, своего ответа в ленту не кладёт — иначе догон, стартовавший до выхода,
     * вернул бы в очищенную ленту переписку прежнего пользователя. Отмены задач для этого
     * мало: часть догонов запускается без хранимого `Job`.
     */
    private val identityEpoch = AtomicInteger()

    /**
     * Устройство, чьему треду принадлежит лента. Рукопожатие может вернуть ДРУГОЕ устройство того
     * же человека (отставная строка восстановлена, либо заведена новая): серверные id глобальны,
     * поэтому курсор прежнего треда пропустил бы строки нового, что старше его. Сверяется с
     * [ApiClient.deviceRevision] перед слиянием любой страницы.
     */
    private var knownDeviceRevision = 0

    internal companion object {
        /** Периоды догона — те же, что у веб-виджета. `var` ради тестов (там 50 мс). */
        var managerPollIntervalMs = 6_000L
        var idlePollIntervalMs = 12_000L
        /** Потолок страниц за один догон: цикл не имеет права стать бесконечным. */
        const val MAX_CATCH_UP_PAGES = 5
        /**
         * Стартовый хвост ленты: экран открывается с последними сообщениями, а не ждёт всю
         * переписку. Остальное — страницами [OLDER_PAGE_LIMIT] при прокрутке вверх.
         */
        const val LATEST_LIMIT = 30
        const val INITIAL_HISTORY_LIMIT = 3
        const val OLDER_PAGE_LIMIT = 20
        /** Потолок вложений на сообщение — контракт бэкенда (`uploadIds[] ≤ 10`). */
        const val MAX_ATTACHMENTS = 10
        /**
         * Сколько страниц [OLDER_PAGE_LIMIT] догружается при старте ленты, чтобы дойти до первого
         * непрочитанного. Дальше лента открывается на самом старом загруженном непрочитанном, а
         * остальное подгружает прокрутка вверх.
         */
        const val MAX_UNREAD_BACKFILL_PAGES = 3

        /**
         * RFC 4122 (версии 1–5) — ровно то, что принимает сервер. Строка ленты, заведённая
         * хостом со своим id, уезжает старым путём (без `clientMessageId`), а не получает 400.
         */
        private val UUID_RE =
            Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$")
    }

    /** Открыть сессию и подтянуть историю прошлого диалога (если он восстановлен сервером). */
    @MainThread
    fun start() = startSession(latest = false)

    /** Сразу последние 30 строк, без ожидания страниц до первого непрочитанного. */
    @MainThread
    fun startLatest() = startSession(latest = true)

    /** Дождаться именно стартовой страницы, даже когда в памяти осталась готовая предыдущая. */
    @MainThread
    suspend fun awaitOpeningHistory() {
        startJob?.join()
    }

    private fun startSession(latest: Boolean) {
        latestFirst = latest
        val opening = !screenVisible
        screenVisible = true
        inBackground = false
        catchUpSuspended = false
        // Отметка прочитанного — ДО того, как лента станет прочитанной: от неё экран ищет первое
        // непрочитанное и ставит разделитель.
        readTracker.onScreenOpened(store.messages, conversationKnown = client.conversationId != null)
        if (startJob?.isActive == true) return

        // Сессия уже поднята: контроллер живёт в синглтоне SDK и переживает закрытие экрана.
        // Второй handshake не нужен (каждый — ещё один jti в allowlist и upsert устройства),
        // НО пока экран был закрыт, менеджер мог ответить. Раньше здесь стоял молчаливый
        // выход, и повторное открытие чата ленту не перечитывало вовсе.
        if (latest && opening && !store.sending) {
            startJob = launchSession(silent = false)
            return
        }
        if (store.state.value.ready) {
            scope.launch { catchUp(silent = true) }
            startPolling()
            return
        }
        startJob = launchSession(silent = false)
    }

    /**
     * Рукопожатие и стартовая история. [silent] — старт без экрана (`refresh()` при закрытом чате,
     * фоновый опрос): его ошибка экран не красит, если экран к её моменту так и не открыли.
     * Опрос запускается, только если экран на виду.
     */
    private fun launchSession(silent: Boolean): Job {
        val startedEpoch = identityEpoch.get()
        sessionError = null
        return scope.launch {
            try {
                if (latestFirst) client.validToken() else client.openSession()
                // Пока шло рукопожатие, сменился пользователь: состоянием владеет уже новый старт.
                if (identityEpoch.get() != startedEpoch) return@launch
                store.setError(null)
                // История подтягивается всегда: диалог у канала один на устройство, и после
                // переустановки экрана лента обязана прийти с сервера, а не остаться пустой.
                loadHistory()
                if (identityEpoch.get() != startedEpoch) return@launch
                store.setReady(true)
                if (screenVisible) startPolling()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (identityEpoch.get() != startedEpoch) return@launch
                sessionError = e
                store.setReady(false)
                if (!silent || screenVisible) store.setError(chatError(e))
            }
        }
    }

    /**
     * Сменился пользователь (`MeerBot.identify`): лента прежнего уходит сразу, не дожидаясь
     * сети. Задачи прежней сессии отменяются, `ready` сбрасывается — следующее открытие
     * обязано пройти рукопожатие заново. Если экран сейчас на виду, он перезапускается сам;
     * закрытый экран сети не трогает.
     */
    @MainThread
    internal fun resetForIdentityChange() {
        val wasVisible = screenVisible
        identityEpoch.incrementAndGet()
        // Отметки прочитанного и «есть переписка» принадлежали прежнему человеку.
        receipts.reset(clear = true)
        readTracker.reset()
        resetReactionSync()
        catchUpSuspended = false
        stop()
        pendingOutgoing.clear()
        pendingTaps.clear()
        store.resetForIdentityChange()
        if (wasVisible) startSession(latestFirst)
    }

    fun setDraft(text: String) = store.setDraft(text)

    val conversationIds: StateFlow<Long?> get() = client.conversationIds
    val quickReplies: StateFlow<List<QuickReply>> get() = client.quickReplies
    private val pendingTaps = mutableMapOf<String, ApiClient.ChatTap>()
    // Последовательность начала GET и завершения PUT/SSE. Запоздалые ответы не
    // должны возвращать ни свою снятую реакцию, ни старую реакцию оператора.
    private var syncVersion = 0L
    private var modeVersion = 0L

    // Режим относится ко всему диалогу. Строки из запоздалого GET ещё нужны,
    // но более свежему запросу или живому событию принадлежит приоритет режима.
    private fun applyMode(mode: ChatMode, version: Long = ++syncVersion) {
        if (version <= modeVersion) return
        modeVersion = version
        store.setMode(mode)
    }

    private val visitorVersions = mutableMapOf<Long, Long>()
    private val managerVersions = mutableMapOf<Long, Long>()
    private var beforeReactionId: Long? = null

    private fun resetReactionSync() {
        visitorVersions.clear()
        managerVersions.clear()
        beforeReactionId = null
    }

    // Половина окна всегда за последними сообщениями, вторая обходит более
    // старые по id, поэтому непрерывное поступление новых строк не мешает догону.
    private fun nextReactionIds(): List<Long> {
        val ids = store.messages.asReversed().asSequence()
            .filter { it.supportsInteractions }
            .mapNotNull { it.serverId?.takeIf { id -> id in 1L..Int.MAX_VALUE.toLong() } }
            .distinct().toList()
        if (ids.size <= REACTION_LIMIT) {
            beforeReactionId = null
            return ids
        }
        val recent = ids.take(REACTION_LIMIT / 2)
        val older = ids.drop(recent.size)
        val bound = beforeReactionId
        val offset = if (bound == null) 0 else older.indexOfFirst { it < bound }.coerceAtLeast(0)
        val window = older.drop(offset).take(REACTION_LIMIT - recent.size)
        beforeReactionId = if (offset + window.size == older.size) null else window.last()
        return recent + window
    }

    private fun orderedChange(change: ChatStreamEvent.Reaction, version: Long): ChatStreamEvent.Reaction {
        val id = change.messageId
        val visitor = change.hasReaction && version >= (visitorVersions[id] ?: 0)
        val manager = change.hasManagerReaction && version >= (managerVersions[id] ?: 0)
        if (visitor) visitorVersions[id] = version
        if (manager) managerVersions[id] = version
        return change.copy(hasReaction = visitor, hasManagerReaction = manager)
    }

    private val reactionRequests = mutableSetOf<Pair<Int, Long>>()
    private val ratingRequests = mutableSetOf<Triple<Int, Long, String>>()

    @MainThread
    fun reply(messageId: Long, button: MessageButton) {
        if (button.type != "reply" || button.id == null) return
        sendTap(button.text, ApiClient.ChatTap(button.id, messageId))
    }

    @MainThread
    fun reply(question: QuickReply) {
        if (question in quickReplies.value) sendTap(question.text, ApiClient.ChatTap(question.id))
    }

    private fun sendTap(text: String, tap: ApiClient.ChatTap) {
        if (store.sending || store.mode == ChatMode.Closed) return
        store.setRetryable(null)
        val row = store.appendUserMessage(text)
        pendingTaps[row.id] = tap
        run(text, row.id)
    }

    /** Изменяет только подтверждённую строку текущего треда. null снимает реакцию. */
    @MainThread
    suspend fun setReaction(messageId: Long, emoji: String?) {
        val epoch = identityEpoch.get()
        val revision = client.deviceRevision
        val key = epoch to messageId
        if (store.messages.none { it.serverId == messageId && it.supportsInteractions } ||
            !reactionRequests.add(key)
        ) throw MeerBotError.Cancelled
        try {
            client.setReaction(messageId, emoji)
            if (epoch != identityEpoch.get() || revision != client.deviceRevision) throw MeerBotError.Cancelled
            visitorVersions[messageId] = ++syncVersion
            store.recordReaction(messageId, emoji)
        } finally {
            reactionRequests.remove(key)
        }
    }

    @MainThread
    fun rate(messageId: Long, button: MessageButton, score: Int) {
        val id = button.id ?: return
        if (button.type != "rating" || button.value != null || score !in button.scores) return
        val epoch = identityEpoch.get()
        val key = Triple(epoch, messageId, id)
        if (!ratingRequests.add(key)) return
        scope.launch {
            try {
                if (identityEpoch.get() != epoch) return@launch
                val confirmed = client.action(messageId, id, score = score)
                if (confirmed !in button.scores) throw MeerBotError.InvalidResponse
                if (identityEpoch.get() == epoch && confirmed != null) store.recordRating(messageId, id, confirmed)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (identityEpoch.get() == epoch) store.setError(chatError(error))
            } finally {
                ratingRequests.remove(key)
            }
        }
    }

    @MainThread
    fun trackClick(messageId: Long, id: String, attachment: Boolean = false) {
        val epoch = identityEpoch.get()
        scope.launch {
            try {
                if (identityEpoch.get() == epoch) client.action(messageId, id, attachment)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                SdkLog.warn("click_failed: ${error.javaClass.simpleName}")
            }
        }
    }

    /**
     * Байты выбранных вложений, ждущие загрузки, по id строки ленты. Держатся до тех пор, пока
     * на сообщение не пришёл ответ (тогда повтор не нужен): повтор берёт их отсюда и грузит
     * заново — тот же `clientMessageId` не даст дубля на сервере. Только главный поток.
     */
    private val pendingOutgoing = mutableMapOf<String, List<OutgoingAttachment>>()

    @MainThread
    fun send(text: String) = send(text, emptyList())

    /**
     * Отправить сообщение с вложениями. Порядок: оптимистичная строка с ЛОКАЛЬНЫМИ вложениями
     * (рисуются из [LocalMediaCache], свой файл незачем качать обратно) появляется сразу; загрузка
     * (`POST /mobile/upload`) идёт уже в [run] перед стримом. Сбой загрузки не теряет ни текст, ни
     * вложения: строка помечается недоставленной, «Повторить» грузит их заново.
     *
     * Пустой текст при непустых вложениях разрешён. Больше [MAX_ATTACHMENTS] не отправляем —
     * лишнее обрезаем (экран не должен был позволить их выбрать).
     */
    @MainThread
    fun send(text: String, attachments: List<OutgoingAttachment>) {
        enqueue(text, attachments, null)
    }

    /** false — исходная строка уже недоступна или отправка заблокирована, черновик надо сохранить. */
    @MainThread
    fun sendReply(text: String, attachments: List<OutgoingAttachment>, replyToMessageId: Long): Boolean {
        if (replyToMessageId <= 0) return false
        val quote = store.messages.firstOrNull { it.serverId == replyToMessageId }?.quote() ?: return false
        return enqueue(text, attachments, quote)
    }

    private fun enqueue(text: String, attachments: List<OutgoingAttachment>, quote: MessageQuote?): Boolean {
        val trimmed = text.trim()
        val capped = attachments.take(MAX_ATTACHMENTS)
        if ((trimmed.isEmpty() && capped.isEmpty()) || store.sending || store.mode == ChatMode.Closed) return false
        store.setRetryable(null)
        store.clearDraft()
        val localAttachments = capped.map { outgoing ->
            val mediaId = Attachment.LOCAL_PREFIX + UUID.randomUUID()
            LocalMediaCache.put(mediaId, outgoing.bytes)
            Attachment(
                mediaId = mediaId,
                kind = outgoing.kind,
                mime = outgoing.mime,
                fileName = outgoing.fileName,
                size = outgoing.size,
            )
        }
        val userMessage = store.appendUserMessage(trimmed, localAttachments, quote)
        if (capped.isNotEmpty()) pendingOutgoing[userMessage.id] = capped
        run(trimmed, userMessage.id)
        return true
    }

    /**
     * Повторить последнюю неудачную отправку.
     *
     * Повторяется СТРОКА ленты, помеченная недоставленной, и её же текст. Нет такой строки —
     * повторять нечего: пометку снимает только слияние, узнавшее сообщение на сервере, и
     * устаревший текст «Повторить» просто снимается. Раньше здесь стоял запасной `send(text)`,
     * и повтор после такого слияния отправлял уже доставленное сообщение второй раз — с дублем
     * в треде и вторым платным ответом модели. Паритет с iOS.
     */
    @MainThread
    fun retry() {
        // Отправка уже идёт (двойной тап по «Повторить», либо пользователь успел написать
        // ещё раз) — второй поток отменил бы первый и увёл его сообщение в «недоставленные».
        // Закрытый диалог не принимает сообщений: запрос вернулся бы ошибкой.
        if (store.sending || store.mode == ChatMode.Closed) return
        if (store.state.value.retryable == null) return
        val failed = store.messages.lastOrNull { it.failed && it.role == "user" }
        if (failed == null) store.setRetryable(null) else retryMessage(failed.id)
    }

    /** Для кнопки строки: локальный [ChatMessage.id] остаётся тем же и после подтверждения сервером. */
    @MainThread
    fun retryMessage(messageId: String): Boolean {
        if (store.sending || store.mode == ChatMode.Closed) return false
        val failed = store.messages.firstOrNull {
            it.id == messageId && it.failed && it.role == "user"
        } ?: return false
        // Нельзя молча отправить только текст, если недоступны байты вложений.
        if (failed.attachments.isNotEmpty() && pendingOutgoing[messageId].isNullOrEmpty()) return false
        store.setRetryable(null)
        store.setFailed(failed.id, false)
        store.markResent(failed.id)
        run(failed.content, failed.id)
        return true
    }

    /**
     * Привести ленту к серверной: вызывается, когда приложение вернулось на передний план
     * или получило пуш от своего бэкенда о новом ответе менеджера.
     *
     * Выбирать диалог клиенту нечем: у канала он один на устройство, сервер резолвит его
     * по токену. Раньше здесь был `openConversation(id)` — вместе с виджетным контрактом
     * ушёл и он.
     */
    fun refresh() {
        scope.launch { refreshNow(silent = false) }
    }

    /**
     * Догнать ленту при закрытом экране. Сессии ещё нет (процесс поднят пушем, фоновый опрос
     * desktop после перезапуска) — рукопожатие и стартовая история, но ТОЛЬКО если у установки
     * уже есть переписка: иначе строку устройства на сервере заводил бы каждый, кто чат не
     * открывал. Новые входящие при закрытом экране уходят событием [ReadTracker.incomingMessages].
     *
     * @return ошибка догона; `null` — догнали либо догонять нечего (переписки нет).
     */
    internal suspend fun refreshNow(silent: Boolean): Throwable? {
        if (!store.state.value.ready) {
            if (!hasConversation()) return null
            val job = startJob?.takeIf { it.isActive } ?: launchSession(silent = true).also { startJob = it }
            job.join()
            if (store.state.value.ready) return null
            return sessionError ?: MeerBotError.Cancelled
        }
        return catchUp(silent)
    }

    /** У установки есть переписка: сервер назвал диалог или лента хоть раз несла серверные строки. */
    internal fun hasConversation(): Boolean = client.conversationId != null || readTracker.hasConversation

    /** Отметка прочитанного на момент открытия экрана — от неё экран ищет первое непрочитанное. */
    internal val unreadAnchor: StateFlow<Long?> get() = readTracker.openAnchor

    /** Сообщить трекеру прочитанного текущую ленту и видимость экрана. */
    private fun observeFeed() {
        readTracker.observe(store.messages, visible = isScreenVisible, conversationKnown = client.conversationId != null)
    }

    /**
     * Приложение вернулось на передний план: догоняем немедленно, не дожидаясь тика.
     * Зовётся экраном SDK; хосту со своим UI доступен через `MeerBot.chatController()`.
     */
    @MainThread
    fun onEnterForeground() {
        if (inBackground) {
            inBackground = false
            // Лента снова на виду — то, что пришло за время фона, прочитано.
            if (screenVisible) observeFeed()
        }
        // Остановленный догон не будим: сессия не восстановилась, и каждый возврат из фона
        // снова делал бы рукопожатие и две истории.
        if (!screenVisible || !store.state.value.ready || catchUpSuspended) return
        scope.launch { catchUp(silent = true) }
        startPolling()
    }

    /** Ушли в фон: опрос останавливаем — там он даёт только трафик. */
    @MainThread
    fun onEnterBackground() {
        inBackground = true
        stopPolling()
    }

    /**
     * Идентификатор диалога — непрозрачен и действителен только в паре с каналом
     * `mobile_app`. Нужен хост-приложению ровно для одного: не показывать свой пуш о
     * диалоге, который открыт на экране.
     */
    val conversationId: Long? get() = client.conversationId

    /**
     * Байты вложения для отрисовки/скачивания. Своё, ещё не подтверждённое сервером вложение
     * (`mediaId` с префиксом [Attachment.LOCAL_PREFIX]) берётся из [LocalMediaCache] — качать его
     * обратно незачем; иначе — авторизованный `GET /mobile/media/<messageId>/<mediaId>`.
     *
     * @throws MeerBotError сеть/401/пропавшее медиа — вызывающий (экран) рисует заглушку.
     */
    suspend fun mediaBytes(messageServerId: Long?, attachment: Attachment): ByteArray {
        LocalMediaCache.get(attachment.mediaId)?.let { return it }
        val messageId = messageServerId
            ?: throw MeerBotError.InvalidResponse
        return client.fetchMedia(messageId, attachment.mediaId)
    }

    @MainThread
    fun stop() {
        screenVisible = false
        stopPolling()
        olderJob?.cancel()
        olderJob = null
        store.setLoadingOlder(false)
        if (latestFirst) store.retainTail(LATEST_LIMIT)
        streamJob?.cancel()
        streamJob = null
        startJob?.cancel()
        startJob = null
        store.setSending(false)
        // `ready` СОЗНАТЕЛЬНО не сбрасываем: сессия жива, и следующее открытие экрана
        // обойдётся догоном вместо новой регистрации устройства.
    }

    // ─── Догон ленты ──────────────────────────────────────────────────────────────────────

    /**
     * Пока экран открыт, лента подтягивается сама.
     *
     * Это ЕДИНСТВЕННЫЙ надёжный канал «менеджер ответил → пользователь увидел»: поток живёт
     * только на время ответа бота, а пуш зависит от бэкенда интегратора. Период считается на
     * каждом витке, поэтому переход диалога к человеку ускоряет догон со следующего тика.
     */
    private fun startPolling() {
        if (catchUpSuspended || pollJob?.isActive == true) return
        pollJob = scope.launch {
            while (isActive && !catchUpSuspended) {
                val mode = store.mode
                val interval =
                    if (mode == ChatMode.Human || mode == ChatMode.PendingEscalation) {
                        managerPollIntervalMs
                    } else {
                        idlePollIntervalMs
                    }
                delay(interval)
                catchUp(silent = true)
            }
        }
    }

    private fun stopPolling() {
        pollJob?.cancel()
        pollJob = null
    }

    /**
     * Подтянуть всё, что появилось после нашего курсора.
     *
     * `silent` — фоновый тик: его ошибки НЕ красят экран. Оборванная сеть у человека, который
     * просто смотрит переписку, не повод показывать «нет связи»; настоящую ошибку он увидит
     * при отправке.
     *
     * Во время отправки догон не идёт: серверная страница принесла бы половину ещё стримящегося
     * ответа и подралась бы с плейсхолдером.
     */
    private suspend fun catchUp(silent: Boolean): Throwable? {
        val state = store.state.value
        if (!state.ready || state.sending) return null
        val startedEpoch = identityEpoch.get()

        try {
            // Цикл `for` с `break`, а НЕ `repeat { … return@repeat }`: последнее возвращает
            // из лямбды, то есть продолжает перебор — догон честно ходил бы за пятой
            // страницей после первой же исчерпывающей. Поймано тестом на числе запросов.
            for (page in 1..MAX_CATCH_UP_PAGES) {
                // Отмена проверяется ПЕРЕД каждой страницей: закрытый экран не должен
                // дочитывать длинную ленту. Уже отправленный запрос при этом долетит —
                // оборвать его на полпути нечем, да и незачем: ответ просто отбрасывается.
                // Паритет с iOS (`ChatController.catchUp`).
                if (!currentCoroutineContext().isActive) return null
                reconcileDevice()
                val revision = client.deviceRevision
                val cursor = store.lastServerMessageId
                val requestVersion = ++syncVersion
                val response = client.historyWithReactions(
                    since = cursor.takeIf { it > 0 }, limit = 50,
                    reactionIds = nextReactionIds(),
                )
                if (identityEpoch.get() != startedEpoch) return null
                // Устройство сменилось, пока шёл запрос: страница отобрана по курсору прежнего
                // треда и полной не является — курсор сбрасывается, страница перечитывается.
                if (client.deviceRevision != revision) {
                    reconcileDevice()
                    continue
                }
                applyMode(response.mode, requestVersion)
                mergeHistory(historyBatch(response, requestVersion))
                // Без курсора сервер отдал хвост: `hasMore` значит «выше есть старее», а не
                // «догоняй дальше» — новее хвоста ничего нет, а старое подгрузит прокрутка.
                if (cursor <= 0L) {
                    store.setHasOlder(response.hasMore)
                    break
                }
                if (!response.hasMore) break
            }
            observeFeed()
            // Баннер снимаем, только если повторять нечего: иначе с экрана исчезла бы кнопка
            // «Повторить» вместе с объяснением, почему она там.
            if (store.state.value.retryable == null) store.setError(null)
            // Сессия снова в порядке (догон по явному действию) — фоновый догон возвращается.
            if (catchUpSuspended) {
                catchUpSuspended = false
                if (screenVisible) startPolling()
            }
            return null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (identityEpoch.get() != startedEpoch) return null
            if (e is MeerBotError && e.isExpiredToken) {
                // Клиент уже переподключился один раз, и сервер снова не признал устройство.
                // Молча крутить это каждые 6–12 секунд нельзя: догон встаёт до явного действия,
                // а экран говорит правду даже для фонового тика.
                catchUpSuspended = true
                stopPolling()
                store.setError(chatError(e))
                return e
            }
            if (!silent) store.setError(chatError(e))
            return e
        }
    }

    // ─── Поток ────────────────────────────────────────────────────────────────────────────

    private fun run(text: String, userMessageId: String) {
        streamJob?.cancel()
        store.setError(null)
        store.setSending(true)
        val placeholderId = store.appendAssistantPlaceholder().id
        // Эпоха — на момент отправки, а не провала: иначе смена пользователя, случившаяся во
        // время отправки, не отличалась бы от провала в той же сессии.
        val sentInEpoch = identityEpoch.get()

        // `clientMessageId` = id строки ленты: повтор берёт ту же строку, значит шлёт тот же id,
        // и сервер не сохранит сообщение дважды и не оплатит второй ответ.
        val clientMessageId = userMessageId.lowercase().takeIf { UUID_RE.matches(it) }

        val outgoing = pendingOutgoing[userMessageId].orEmpty()
        val replyToMessageId = store.messages.firstOrNull { it.id == userMessageId }?.replyTo?.id

        streamJob = scope.launch {
            // Итог потока: закончил ли сервер сам (`[DONE]`, ошибка, таймаут, рестарт) — отличает
            // завершённую отправку от оборванной отменой — и дал ли он ответ.
            val outcome = StreamOutcome()
            try {
                // Вложения грузятся ПЕРЕД стримом: сбой (сеть, 415, 429) прилетит сюда же
                // исключением и уйдёт в [handleFailure] — строка станет недоставленной с
                // «Повторить», а текст и вложения не потеряются. Повтор грузит заново; тот же
                // `clientMessageId` не даст серверу дубля.
                val uploadIds = outgoing.map { client.uploadAttachment(it.bytes, it.fileName, it.mime).uploadId }
                val tap = pendingTaps[userMessageId]
                client.sendMessage(text, clientMessageId, uploadIds, tap, replyToMessageId).collect {
                    handle(it, userMessageId, placeholderId, outcome)
                }
                outcome.serverFinished = true
                store.finalizeAssistant(placeholderId)
                store.dropEmptyPlaceholder(placeholderId)
                store.setSending(false)
                // Разовый догон сразу после потока: он проставляет серверные id только что
                // отправленному сообщению и ответу. Без него первый тик поллинга принёс бы
                // обе строки как «новые», и слияние держалось бы на совпадении текста.
                catchUp(silent = true)
                // Поток закрылся без ответа (`event: error` после сохранения сообщения, таймаут,
                // плановый рестарт): сообщение на сервере есть, ответа нет — «Повторить»
                // безопасен, повтор с тем же id ответ догенерирует.
                if (!outcome.answered) offerRetryIfUnanswered(userMessageId, text, outcome.error)
                // Ответ есть — повтор больше не нужен, байты вложений можно отпустить.
                if (outcome.answered || store.isSettled(userMessageId)) {
                    pendingOutgoing.remove(userMessageId)
                    pendingTaps.remove(userMessageId)
                }
            } catch (e: CancellationException) {
                // Отмена приходит от stop() (экран закрыт, приложение ушло в фон), от новой
                // отправки или от смены пользователя. Общий флаг отправки не трогаем — им уже
                // владеет stop() или новая задача.
                if (outcome.serverFinished || identityEpoch.get() != sentInEpoch) {
                    store.finalizeAssistant(placeholderId)
                    store.dropEmptyPlaceholder(placeholderId)
                } else {
                    settleCancelledSend(text, userMessageId, placeholderId)
                }
                throw e
            } catch (e: Throwable) {
                handleFailure(e, text, userMessageId, placeholderId, sentInEpoch)
            }
        }
    }

    /** Итог одного потока: см. использование в [run]. */
    private class StreamOutcome {
        /** Сервер закончил сам, а не был отменён изнутри приложения. */
        var serverFinished = false
        /** На сообщение пришёл ответ (ИИ дописал, ответил менеджер) — «Повторить» не нужен. */
        var answered = false
        /** Ошибка из потока: догон снимет баннер, а «Повторить» обязан вернуть его. */
        var error: ChatError? = null
    }

    private fun handle(
        event: ChatStreamEvent,
        userMessageId: String,
        placeholderId: String,
        outcome: StreamOutcome,
    ) {
        when (event) {
            is ChatStreamEvent.Meta -> {
                // Рукопожатие внутри отправки могло вернуть другое устройство: серверные строки
                // прежнего треда уходят до того, как в ленту сядет подтверждённый id.
                reconcileDevice()
                applyMode(event.mode)
                val accepted = event.clientMessageId
                val serverId = event.userMessageId
                if (accepted != null && serverId != null) {
                    store.markClientIdsSupported()
                    // Приём подтверждён сервером: строка узнана по id, а не по тексту.
                    if (accepted.equals(userMessageId, ignoreCase = true)) {
                        store.confirmUserMessage(userMessageId, serverId)
                    }
                }
            }

            is ChatStreamEvent.ContentDelta ->
                store.updateAssistantContent(placeholderId, event.text)

            is ChatStreamEvent.Done -> {
                store.finalizeAssistant(placeholderId)
                store.dropEmptyPlaceholder(placeholderId)
                store.setSending(false)
                outcome.answered = true
                outcome.serverFinished = true
            }

            is ChatStreamEvent.Routing -> {
                if (store.appendRoutingEvent(mapMessage(event.message))) modeVersion = ++syncVersion
            }

            is ChatStreamEvent.Reaction -> {
                if (store.messages.any { it.serverId == event.messageId }) {
                    store.recordReactions(orderedChange(event, ++syncVersion))
                }
            }

            is ChatStreamEvent.Manager -> if (event.message.isBroadcast) {
                // Рассылка бэкенда приложения: служебное сообщение. Индикатор «печатает» не
                // трогаем и ответом на отправку не считаем — это не реакция на сообщение
                // пользователя.
                if (event.message.receiptBroadcast) receipts.outbound(event.message.messageId)
                store.appendBroadcastMessage(
                    content = event.message.text,
                    serverId = event.message.messageId.takeIf { it > 0L },
                    attachments = event.message.attachments,
                    buttons = event.message.buttons,
                    replyTo = event.message.replyTo,
                    reaction = event.message.reaction,
                    managerReaction = event.message.managerReaction,
                )
            } else {
                store.appendOperatorMessage(
                    event.message.text,
                    event.message.authorName,
                    event.message.attachments,
                    serverId = event.message.messageId.takeIf { it > 0L },
                    replyTo = event.message.replyTo,
                    reaction = event.message.reaction,
                    managerReaction = event.message.managerReaction,
                )
                store.setOperatorTyping(null)
                outcome.answered = true
            }

            is ChatStreamEvent.Escalation -> applyMode(ChatMode.PendingEscalation)

            is ChatStreamEvent.ForwardedToManager -> applyMode(event.mode)

            // Живое соединение — снимаем баннер предыдущей ошибки.
            is ChatStreamEvent.Heartbeat -> store.setError(null)

            is ChatStreamEvent.ServerError -> {
                store.finalizeAssistant(placeholderId)
                store.dropEmptyPlaceholder(placeholderId)
                store.setSending(false)
                val error = chatError(MeerBotError.Stream(event.code, event.message))
                store.setError(error)
                outcome.error = error
                outcome.serverFinished = true
            }

            is ChatStreamEvent.Timeout -> {
                store.finalizeAssistant(placeholderId)
                store.setSending(false)
                outcome.serverFinished = true
            }

            is ChatStreamEvent.Shutdown -> {
                // Плановый рестарт сервера — не сетевой сбой. Ответ уже могли дописать в БД.
                // История вливается, а не заменяет ленту, поэтому недописанный пузырь убираем
                // сами, если сервер ответ дописал. Смена пользователя между шагами безопасна:
                // `fetchHistory` сверяет эпоху, а id прежней ленты в новой не найдутся.
                store.finalizeAssistant(placeholderId)
                store.setSending(false)
                outcome.serverFinished = true
                scope.launch {
                    runCatching { loadHistory() }
                    settleInterruptedReply(userMessageId, placeholderId)
                }
            }

            is ChatStreamEvent.Unknown -> Unit
        }
    }

    /**
     * Сервер сообщение принял (строка подтверждена по `clientMessageId`), но ответа так и нет:
     * пользователю нужен «Повторить». Повтор идемпотентен — тот же id не сохранит сообщение
     * второй раз, а ответ догенерирует, если его всё ещё нет.
     *
     * Ответ уже есть (или диалог ведёт человек — ответ придёт от него) — кнопка не нужна.
     * Строка не подтверждена по id: старый сервер либо запрос не дошёл — решает прежнее правило
     * по месту вызова.
     */
    private fun offerRetryIfUnanswered(userMessageId: String, text: String, error: ChatError? = null): Boolean {
        if (!store.isIdConfirmed(userMessageId)) return false
        if (store.isSettled(userMessageId)) return false
        // Догон мог снять баннер. Восстанавливаем его в том же снимке, что и повтор.
        store.offerRetry(userMessageId, text, error)
        return true
    }

    /**
     * Рукопожатие вернуло другое устройство: серверные строки и курсор в ленте — из треда
     * прежнего, и с ними догон пропустил бы часть нового треда (id сообщений глобальные).
     *
     * @return `true` — лента сброшена, историю нужно читать с нуля.
     */
    private fun reconcileDevice(): Boolean {
        val revision = client.deviceRevision
        if (revision == knownDeviceRevision) return false
        knownDeviceRevision = revision
        receipts.reset(clear = false)
        resetReactionSync()
        store.resetForDeviceChange()
        return true
    }

    /**
     * Отправку отменили изнутри приложения — `stop()` (экран закрыт, приложение ушло в фон) или
     * новая отправка — до того, как сервер закончил ответ. Паритет с iOS `settleCancelledSend`.
     *
     * Сообщение без серверного эха — НЕДОСТАВЛЕННОЕ: дошёл ли запрос, не знает никто, а молча
     * пропасть оно не имеет права. Раньше отмена только убирала пустой пузырь, и сообщение,
     * чья регистрация ещё шла, оставалось в ленте без пометки и без «Повторить». Если запрос всё
     * же дошёл, догон при следующем показе экрана узнает эхо, снимет пометку и «Повторить».
     * Эхо уже известно — сообщение доставлено, повтор отправил бы его второй раз. Баннер не
     * ставится: ошибки связи не было.
     *
     * Недописанный пузырь убирается: сервер на обрыв соединения прерывает генерацию, и обрывок
     * окончательной версией не станет — что сервер сохранил, принесёт догон. Сообщения нет в
     * ленте (её сбросил `reset()`) — повторять нечего.
     */
    private fun settleCancelledSend(text: String, userMessageId: String, placeholderId: String) {
        if (store.messages.firstOrNull { it.id == placeholderId }?.serverId == null) {
            store.removeMessage(placeholderId)
        }
        val message = store.messages.firstOrNull { it.id == userMessageId } ?: return
        // Сервер подтвердил приём по `clientMessageId`: серверный id у строки есть, но ответа
        // может не быть — тогда «Повторить» нужен, и он безопасен (тот же id).
        if (store.isIdConfirmed(userMessageId)) {
            offerRetryIfUnanswered(userMessageId, text)
            return
        }
        if (message.serverId != null) return
        store.offerRetry(userMessageId, text)
    }

    /**
     * Обрыв или ошибка транспорта. Частично полученный текст не выбрасываем, состояние
     * пытаемся привести к серверному: если диалог уже заведён — перечитываем ленту.
     */
    private suspend fun handleFailure(
        error: Throwable,
        text: String,
        userMessageId: String,
        placeholderId: String,
        sentInEpoch: Int,
    ) {
        store.setSending(false)
        store.finalizeAssistant(placeholderId)
        store.dropEmptyPlaceholder(placeholderId)

        // Пользователь сменился: сообщение принадлежит прежнему, его новой ленте ни баннер, ни
        // «Повторить» не нужны. Только это и делает отмену безобидной.
        if (identityEpoch.get() != sentInEpoch) return
        val startedEpoch = sentInEpoch

        store.setError(chatError(error))

        // Отмена в той же эпохе — рукопожатие исчерпало попытки, пока хост менял токены. Сессии
        // нет, сообщение не ушло: молча проглотить её значило бы потерять его без следа.
        if (error is MeerBotError.Cancelled) {
            store.offerRetry(userMessageId, text)
            return
        }

        // Ответ мог быть дописан сервером, пока рвалось соединение. Историю вливаем, а
        // доставкой считаем только эхо ЭТОГО сообщения с ответом после него. Раньше хватало
        // «лента кончается ответом»: прошлый ответ бота выдавал недошедшее сообщение за
        // доставленное, замена ленты стирала его, и «Повторить» не было.
        // Диалога нет (сервер не прислал `meta`) — сообщение до него не дошло, и лишний запрос
        // истории ничего не решил бы (паритет с iOS).
        val batch = if (client.conversationId != null) runCatching { fetchHistory() }.getOrNull() else null
        // Пользователь сменился, пока шёл запрос: его новой ленте чужой «Повторить» не нужен.
        if (identityEpoch.get() != startedEpoch) return
        if (batch != null) {
            mergeHistory(batch)
            observeFeed()
            if (settleInterruptedReply(userMessageId, placeholderId)) return
        }
        // Строка подтверждена сервером по id: ответ есть — повторять нечего, ответа нет —
        // «Повторить» с тем же id безопасен. Ошибка до подтверждения (409, обрыв до `meta`)
        // сюда не попадает: ниже прежнее правило, и сообщение помечается недоставленным.
        if (store.isIdConfirmed(userMessageId)) {
            offerRetryIfUnanswered(userMessageId, text)
            return
        }

        store.offerRetry(userMessageId, text)
    }

    /**
     * История треда, ВЛИТАЯ в ленту.
     *
     * Не замена: пользователь пишет, как только открылся экран, и ответ стартовой истории
     * приходит уже после отправки. Замена убирала с экрана отправленное сообщение и
     * стримящийся ответ — при том что сообщение могло уже дойти до сервера. Слияние
     * сохраняет неподтверждённые строки, узнаёт эхо своих и ставит историю над ними.
     */
    private suspend fun loadHistory() {
        if (latestFirst) {
            val tail = fetchHistory(LATEST_LIMIT) ?: return
            mergeHistory(tail)
            store.setHasOlder(tail.hasMore)
            store.retainTail(LATEST_LIMIT)
            val retained = store.messages.mapNotNull { it.serverId }.toSet()
            visitorVersions.keys.retainAll(retained)
            managerVersions.keys.retainAll(retained)
            observeFeed()
            return
        }
        // Догрузка до первого непрочитанного — только для ленты без серверных строк (старт
        // процесса, смена пользователя или устройства): у уже загруженной ленты разрыва нет,
        // догон приносит всё новее курсора.
        val readBefore = if (store.oldestServerMessageId == null) readTracker.lastReadId else null
        val startedEpoch = identityEpoch.get()
        val tail = fetchHistory(INITIAL_HISTORY_LIMIT) ?: return
        val revision = client.deviceRevision
        val older = ArrayList<HistoryBatch>()
        var hasOlder = tail.hasMore
        if (readBefore != null) {
            var oldest = tail.items.mapNotNull { it.serverId }.minOrNull()
            while (hasOlder && oldest != null && oldest > readBefore && older.size < MAX_UNREAD_BACKFILL_PAGES) {
                val requestVersion = ++syncVersion
                val page = try {
                    client.history(before = oldest, limit = OLDER_PAGE_LIMIT)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    // Не дошли до первого непрочитанного — лента откроется на самом старом
                    // загруженном, остальное подгрузит прокрутка вверх.
                    SdkLog.warn("unread_backfill_failed", e)
                    break
                }
                // Страница от прежнего пользователя или треда — хвост тоже уже не его.
                if (identityEpoch.get() != startedEpoch || client.deviceRevision != revision) return
                val batch = historyBatch(page, requestVersion)
                older += batch
                hasOlder = page.hasMore
                oldest = batch.items.mapNotNull { it.serverId }.minOrNull()
            }
        }
        // Одним слиянием: экран открывается сразу на первом непрочитанном, а не на хвосте, под
        // который потом подъезжают старые страницы.
        mergeHistory(if (older.isEmpty()) tail else combine(older.asReversed() + tail, hasOlder))
        store.setHasOlder(hasOlder)
        observeFeed()
    }

    private fun combine(batches: List<HistoryBatch>, hasMore: Boolean) = HistoryBatch(
        requestVersion = batches.minOf { it.requestVersion },
        items = batches.flatMap { it.items },
        changes = batches.flatMap { it.changes },
        clientIds = batches.fold(emptyMap()) { acc, b -> acc + b.clientIds },
        clientIdsSupported = batches.any { it.clientIdsSupported },
        hasMore = hasMore,
        supportReadThroughId = batches.mapNotNull { it.supportReadThroughId }.maxOrNull(),
    )

    /**
     * Подгрузить страницу более старых сообщений — экран зовёт, когда пользователь докрутил
     * до начала ленты. Курсор догона не трогает: страница старее всего, что уже в ленте.
     * Ошибка не роняет экран — ставит `olderFailed`, и экран предлагает «Повторить».
     */
    @MainThread
    fun loadOlder() {
        val state = store.state.value
        if (!state.ready || !state.hasOlder || state.loadingOlder || (latestFirst && startJob?.isActive == true)) return
        val before = store.oldestServerMessageId ?: return
        val startedEpoch = identityEpoch.get()
        val revision = client.deviceRevision
        store.setLoadingOlder(true)
        olderJob = scope.launch {
            try {
                val requestVersion = ++syncVersion
                val page = client.history(before = before, limit = if (latestFirst) LATEST_LIMIT else OLDER_PAGE_LIMIT)
                // Сменился пользователь или устройство — страница от чужого треда.
                if (identityEpoch.get() != startedEpoch || client.deviceRevision != revision) {
                    store.setLoadingOlder(false)
                    return@launch
                }
                mergeHistory(historyBatch(page, requestVersion))
                store.setHasOlder(page.hasMore)
                store.setLoadingOlder(false)
                observeFeed()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (identityEpoch.get() != startedEpoch) return@launch
                store.setLoadingOlder(false, failed = true)
            }
        }
    }

    /**
     * Сервер дописал ответ на прерванную отправку: сообщение получило серверный id, и после
     * него есть серверный ответ. Недописанный локальный пузырь тогда лишний — серверная
     * версия ответа уже в ленте, и без удаления пользователь видел бы ответ дважды.
     *
     * Звать ПОСЛЕ слияния истории. Серверный id сообщения засчитывается, только если строка
     * записана после отправки: слияние не отдаёт отправке старую строку с тем же текстом, а
     * проверка здесь держит это правило и на случай его поломки — иначе вчерашнее «да» с
     * ответом после него выдало бы недошедшее сообщение за доставленное без «Повторить».
     */
    private fun settleInterruptedReply(userMessageId: String, placeholderId: String): Boolean {
        val feed = store.messages
        val userServerId = feed.firstOrNull { it.id == userMessageId }?.serverId ?: return false
        if (!store.isAfterSend(userMessageId, userServerId)) return false
        if (feed.none { it.role == "assistant" && (it.serverId ?: 0L) > userServerId }) return false
        if (feed.firstOrNull { it.id == placeholderId }?.serverId == null) {
            store.removeMessage(placeholderId)
        }
        return true
    }

    /**
     * Хвост треда с сервера (без курсора) — для слияния с лентой при старте и после обрыва.
     * `null` — пока шёл запрос, сменился пользователь, и страница принадлежит прежнему.
     */
    private suspend fun fetchHistory(limit: Int = 50): HistoryBatch? {
        val startedEpoch = identityEpoch.get()
        val requestVersion = ++syncVersion
        val page = client.historyWithReactions(limit = limit, reactionIds = nextReactionIds())
        if (identityEpoch.get() != startedEpoch) return null
        // Страница — уже от текущего устройства (запрос без курсора), поэтому серверные строки
        // прежнего треда убираются перед слиянием, а не после.
        reconcileDevice()
        applyMode(page.mode, requestVersion)
        return historyBatch(page, requestVersion)
    }

    /** Страница истории, готовая к слиянию: строки и `clientMessageId` строк пользователя. */
    private class HistoryBatch(
        val requestVersion: Long,
        val changes: List<ChatStreamEvent.Reaction>,
        val items: List<ChatMessage>,
        val clientIds: Map<Long, String>,
        val clientIdsSupported: Boolean,
        val hasMore: Boolean,
        val supportReadThroughId: Long?,
    )

    private fun historyBatch(page: HistoryPage, requestVersion: Long): HistoryBatch {
        receipts.history(page, requestVersion)
        return HistoryBatch(
            requestVersion = requestVersion,
            hasMore = page.hasMore,
            items = mapHistory(page.messages),
            changes = page.messages.mapNotNull { it.interaction } + page.reactions,
            clientIds = page.messages.mapNotNull { item ->
                item.clientMessageId?.let { item.id to it }
            }.toMap(),
            clientIdsSupported = page.clientMessageIdsSupported,
            supportReadThroughId = page.supportReadThroughId,
        )
    }

    private fun mergeHistory(batch: HistoryBatch): Int {
        // Признак поддержки — по наличию ключа у строк пользователя, даже пустого: только он
        // говорит, что молчание сервера об id означает «строка не наша», а не «старый сервер».
        if (batch.clientIdsSupported) store.markClientIdsSupported()
        // До слияния: строки страницы (в том числе старые, `before`) получают флаг сразу при вставке.
        store.noteSupportReadThrough(batch.supportReadThroughId)
        val changes = batch.changes.associate { it.messageId to orderedChange(it, batch.requestVersion) }
        return store.mergeServerMessages(batch.items, batch.clientIds, updateReactions = false, changes = changes)
    }

    private fun mapHistory(items: List<HistoryMessage>): List<ChatMessage> =
        items.map(::mapMessage)

    private fun mapMessage(item: HistoryMessage): ChatMessage =
        ChatMessage(
            id = "srv-${item.id}",
            serverId = item.id,
            role = item.role,
            // Автор берётся из `authorKind`, а не выводится из наличия подписи: менеджер
            // без имени (учётка без ФИО) считался бы ИИ, то есть ответ живого человека в
            // ленте оказывался бы ответом бота. Отсутствие поля — старая сборка платформы,
            // фолбэк на прежнее правило.
            author = if (item.role == "assistant") {
                when {
                    item.authorKind == "manager" -> "manager"
                    item.authorKind != null -> "ai"
                    item.authorName != null -> "manager"
                    else -> "ai"
                }
            } else if (item.isBroadcast || item.routingEvent != null) "system" else null,
            authorName = item.authorName,
            content = item.content,
            timestamp = item.createdAtMs,
            attachments = item.attachments,
            buttons = item.buttons,
            replyTo = item.replyTo,
            reaction = item.reaction,
            managerReaction = item.managerReaction,
            routingEvent = item.routingEvent,
        )

    private fun chatError(error: Throwable): ChatError {
        val meerBotError = error as? MeerBotError ?: MeerBotError.Network(error.message ?: "unknown")
        return ChatError(code = meerBotError.code, messageRes = meerBotError.messageRes)
    }
}
