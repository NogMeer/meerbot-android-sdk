package ru.meerbot.sdk.state

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import ru.meerbot.sdk.MeerBotIncoming

/**
 * Отметки прочитанного, переживающие перезапуск. В SDK — хранилище установки (prefs на Android,
 * `MeerBotSecureStore` хоста на desktop), в тестах и у контроллера, собранного хостом, — память.
 */
internal interface ReadMarkerStore {
    /**
     * Наибольший `serverId` входящего, которое было в ленте, пока экран чата открыт и виден.
     * `null` — точка отсчёта ещё не заведена (первый запуск, обновление с SDK без отметки, смена
     * пользователя): первая же серверная лента принимается прочитанной целиком.
     */
    var lastReadId: Long?

    /**
     * Наибольший `serverId` входящего, которое SDK вообще видел (в том числе при закрытом экране и
     * уже отданное хосту событием). Не меньше [lastReadId]. Держит дедупликацию событий между
     * догонами и перезапусками.
     */
    var lastSeenId: Long?

    /** У установки есть переписка: без неё фоновый опрос не делает ни одного запроса. */
    var hasConversation: Boolean
}

internal class InMemoryReadMarkers : ReadMarkerStore {
    @Volatile override var lastReadId: Long? = null
    @Volatile override var lastSeenId: Long? = null
    @Volatile override var hasConversation: Boolean = false
}

/** Буфер событий: `tryEmit` всегда успешен, самое старое уходит, если хост не читает. */
internal fun newIncomingFlow(): MutableSharedFlow<MeerBotIncoming> =
    MutableSharedFlow(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)

/**
 * «Прочитано / не прочитано» и события новых входящих.
 *
 * Входящее — строка ассистентской роли (оператор или ИИ) с серверным id, уже не стримящаяся.
 * Правила (решение — здесь, контроллер только сообщает ленту и видимость):
 * - экран открыт и виден — всё входящее в ленте прочитано, событий нет (человек видит сам);
 * - экран закрыт — входящее новее [ReadMarkerStore.lastSeenId] отдаётся событием ровно один раз
 *   (по возрастанию id), отметка «видел» сдвигается;
 * - непрочитанные — входящие ленты новее [ReadMarkerStore.lastReadId].
 *
 * Потокобезопасен: слияния идут на потоке scope контроллера, тесты зовут с любого.
 */
internal class ReadTracker(
    private val markers: ReadMarkerStore,
    private val unread: MutableStateFlow<Int> = MutableStateFlow(0),
    private val incoming: MutableSharedFlow<MeerBotIncoming> = newIncomingFlow(),
) {
    private val lock = Any()

    private var authoritative: Int? = null
    fun serverCount(count: Int?) = synchronized(lock) {
        authoritative = count
        unread.value = count ?: 0
    }

    val unreadCount: StateFlow<Int> = unread.asStateFlow()
    val incomingMessages: SharedFlow<MeerBotIncoming> = incoming.asSharedFlow()

    private val anchor = MutableStateFlow<Long?>(null)

    /**
     * Отметка прочитанного на момент последнего открытия экрана — от неё экран ищет первое
     * непрочитанное и рисует разделитель. Фиксирована на время показа: сама отметка двигается,
     * пока экран открыт, а разделитель стоять на месте обязан.
     */
    val openAnchor: StateFlow<Long?> = anchor.asStateFlow()

    val lastReadId: Long? get() = synchronized(lock) { markers.lastReadId }

    val hasConversation: Boolean get() = synchronized(lock) { markers.hasConversation }

    /** Экран открылся: запомнить отметку для прокрутки и отметить видимую ленту прочитанной. */
    fun onScreenOpened(feed: List<ChatMessage>, conversationKnown: Boolean) {
        synchronized(lock) { anchor.value = markers.lastReadId }
        observe(feed, visible = true, conversationKnown = conversationKnown)
    }

    /**
     * Лента изменилась (влита серверная страница) или сменилась видимость экрана.
     *
     * @param conversationKnown сервер уже назвал диалог (`meta` потока, пуш).
     */
    fun observe(feed: List<ChatMessage>, visible: Boolean, conversationKnown: Boolean) {
        val fresh: List<ChatMessage>
        synchronized(lock) {
            val hasServerRows = feed.any { it.serverId != null }
            if ((hasServerRows || conversationKnown) && !markers.hasConversation) markers.hasConversation = true

            val incomingRows = feed.filter(::isIncoming)
            val maxIncoming = incomingRows.maxOfOrNull { it.serverId!! }
            var read = markers.lastReadId
            val seen = markers.lastSeenId ?: 0L
            fresh = when {
                read == null -> {
                    // Отметки нет: пока сервер ленты не дал, отсчитывать не от чего.
                    if (!hasServerRows) {
                        if (authoritative == null) unread.value = 0
                        return
                    }
                    // Первая серверная лента — точка отсчёта: то, что уже было, новостью не
                    // считается (иначе обновление SDK или вход в аккаунт с длинной перепиской
                    // выдали бы десятки «новых» разом).
                    val base = maxIncoming ?: 0L
                    read = base
                    markers.lastReadId = base
                    if (base > seen) markers.lastSeenId = base
                    emptyList()
                }

                visible -> {
                    if (maxIncoming != null && maxIncoming > read) {
                        read = maxIncoming
                        markers.lastReadId = maxIncoming
                    }
                    if (maxIncoming != null && maxIncoming > seen) markers.lastSeenId = maxIncoming
                    emptyList()
                }

                else -> {
                    val watermark = maxOf(read, seen)
                    val news = incomingRows.filter { it.serverId!! > watermark }.sortedBy { it.serverId }
                    news.lastOrNull()?.let { markers.lastSeenId = it.serverId }
                    news
                }
            }
            val readFloor = read
            unread.value = authoritative ?: incomingRows.count { it.serverId!! > readFloor }
        }
        fresh.forEach { incoming.tryEmit(it.toIncoming()) }
    }

    /** Сменился пользователь: отметки, разделитель и счётчик принадлежали прежнему. */
    fun reset() {
        synchronized(lock) {
            markers.lastReadId = null
            markers.lastSeenId = null
            markers.hasConversation = false
            anchor.value = null
            unread.value = 0
        }
    }
}

/** Входящее: ответ ассистентской роли с серверным id, дописанный до конца. */
internal fun isIncoming(message: ChatMessage): Boolean =
    message.role == "assistant" && message.serverId != null && !message.streaming

/**
 * Куда прокрутить ленту при открытии экрана: индекс ПЕРВОГО входящего новее [anchor]; `-1` —
 * непрочитанных нет (или отметки нет вовсе), тогда экран открывается на последнем сообщении.
 */
internal fun firstUnreadIndex(messages: List<ChatMessage>, anchor: Long?): Int {
    if (anchor == null) return -1
    return messages.indexOfFirst { isIncoming(it) && it.serverId!! > anchor }
}

/** Индекс, на котором открывается лента: первое непрочитанное, иначе последнее сообщение. */
internal fun initialScrollIndex(messages: List<ChatMessage>, anchor: Long?): Int {
    if (messages.isEmpty()) return -1
    val unread = firstUnreadIndex(messages, anchor)
    return if (unread >= 0) unread else messages.lastIndex
}

internal fun ChatMessage.toIncoming(): MeerBotIncoming = MeerBotIncoming(
    id = serverId ?: 0L,
    preview = previewOf(content),
    author = if (author == "manager") MeerBotIncoming.Author.Operator else MeerBotIncoming.Author.Assistant,
    authorName = authorName,
    timestampMs = timestamp,
    attachmentCount = attachments.size,
)

/** Превью для уведомления: пробелы схлопнуты, не длиннее потолка, суррогатная пара не рвётся. */
internal fun previewOf(content: String): String {
    val text = content.trim().replace(WHITESPACE, " ")
    val max = MeerBotIncoming.PREVIEW_MAX_LENGTH
    if (text.length <= max) return text
    var cut = max - 1
    if (Character.isHighSurrogate(text[cut - 1])) cut--
    return text.substring(0, cut).trimEnd() + "…"
}

private val WHITESPACE = Regex("\\s+")
