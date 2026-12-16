package ru.meerbot.sdk.network

import org.json.JSONObject
import ru.meerbot.sdk.state.Attachment
import ru.meerbot.sdk.state.ChatMode
import ru.meerbot.sdk.state.MessageButton
import ru.meerbot.sdk.state.MessageQuote
import ru.meerbot.sdk.state.MessageReactions
import ru.meerbot.sdk.state.RoutingEvent

/**
 * Типизированные события чат-стрима.
 *
 * Соответствие бэкенду — `src/app/api/v1/widget/chat/stream/route.ts`:
 *   event: meta                 → {conversationId, mode, escalation}
 *   (без event)                 → OpenAI-совместимый чанк {choices:[{delta:{content}}]}
 *   data: [DONE]                → генерация AI завершена (стрим может остаться открытым
 *                                 ради ответов менеджера в режиме pending_escalation)
 *   event: manager_message      → {messageId, role, text, authorName, createdAt, attachments?,
 *                                 buttons?}; `role: "system"` — рассылка бэкенда приложения
 *   event: escalation           → {triggered, reason, forumTopicId?}
 *   event: forwarded_to_manager → {mode}
 *   event: heartbeat            → {} каждые 15 с
 *   event: usage                → квота (адресовано хелп-виджету кабинета, не мобильному)
 *   event: error                → {code, message}
 *   event: timeout              → достигнут max lifetime (30 мин)
 *   event: shutdown             → плановый рестарт сервера, НЕ сетевой сбой
 *
 * Незнакомое событие — не ошибка: сервер расширяем без ломки клиентов.
 */
sealed class ChatStreamEvent {
    data class Meta(val conversationId: Long, val mode: ChatMode) : ChatStreamEvent() {
        /**
         * Подтверждение приёма отправки: `clientMessageId` запроса, серверный id строки
         * пользователя и признак повтора (сообщение с этим id уже было сохранено раньше).
         *
         * Поля в ТЕЛЕ класса, а не в конструкторе: `equals`/`copy`/`componentN` data-класса их
         * не видят, и приложение, собранное против 0.2.8, не получает `NoSuchMethodError` на
         * обновлении. Сервер без поддержки `clientMessageId` их не присылает — тогда здесь
         * `null`/`false`, и SDK работает по прежним правилам (сверка эха по тексту).
         */
        var clientMessageId: String? = null
            internal set

        var userMessageId: Long? = null
            internal set

        var replayed: Boolean = false
            internal set
    }
    data class ContentDelta(val text: String) : ChatStreamEvent()
    object Done : ChatStreamEvent()
    data class Manager(val message: ManagerMessage) : ChatStreamEvent()
    data class Routing(val message: HistoryMessage) : ChatStreamEvent()
    /** Пропуск поля сохраняет его значение. Явный null снимает реакцию только этого автора. */
    data class Reaction(
        val messageId: Long,
        val reaction: String?,
        val managerReaction: String?,
        val hasReaction: Boolean,
        val hasManagerReaction: Boolean,
    ) : ChatStreamEvent()
    data class Escalation(val triggered: Boolean, val reason: String) : ChatStreamEvent()
    data class ForwardedToManager(val mode: ChatMode) : ChatStreamEvent()
    object Heartbeat : ChatStreamEvent()
    data class ServerError(val code: String, val message: String) : ChatStreamEvent()
    object Timeout : ChatStreamEvent()
    data class Shutdown(val reason: String) : ChatStreamEvent()
    data class Unknown(val name: String) : ChatStreamEvent()

    companion object {
        /**
         * Отображение сырого SSE в типизированное событие. `null` — событие без полезной
         * нагрузки (пустой чанк, keep-alive), его нужно молча пропустить.
         */
        fun from(raw: SseEvent): ChatStreamEvent? {
            if (raw.data == "[DONE]") return Done

            val json = decode(raw.data)

            return when (raw.name) {
                SseReader.DEFAULT_EVENT_NAME -> {
                    val text = json
                        ?.optJSONArray("choices")
                        ?.optJSONObject(0)
                        ?.optJSONObject("delta")
                        ?.optString("content")
                        .orEmpty()
                    if (text.isEmpty()) null else ContentDelta(text)
                }

                "meta" -> Meta(
                    conversationId = json?.optLong("conversationId", -1L) ?: -1L,
                    mode = ChatMode.from(json?.optString("mode")),
                ).apply {
                    // Подтверждение приёма — только целиком: id без серверного номера строки
                    // (или наоборот) ничего не подтверждает и трактуется как старый сервер.
                    if (json != null) {
                        val clientId = json.optStringOrNull("clientMessageId")
                        val userId = if (json.isNull("userMessageId")) 0L else json.optLong("userMessageId", 0L)
                        if (clientId != null && userId > 0L) {
                            clientMessageId = clientId.lowercase()
                            userMessageId = userId
                            replayed = json.optBoolean("replayed", false)
                        }
                    }
                }

                "routing_event" -> json?.routingMessage()?.let { Routing(it) }
                "reaction" -> json?.readReactions()

                "manager_message" -> {
                    val text = json?.optString("text").orEmpty()
                    val attachments = parseAttachments(json?.optJSONArray("attachments"))
                    // Ответ менеджера может нести ТОЛЬКО вложение (текст пустой) — тогда его тоже
                    // показываем. Пусто и без вложений — служебный кадр, пропускаем.
                    if (text.isEmpty() && attachments.isEmpty()) null else Manager(
                        ManagerMessage(
                            messageId = json?.optLong("messageId", 0L) ?: 0L,
                            text = text,
                            authorName = json?.optStringOrNull("authorName"),
                        ).apply {
                            this.attachments = attachments
                            replyTo = json?.readQuote()
                            val update = json?.readReactions()
                            reaction = update?.reaction
                            managerReaction = update?.managerReaction
                            // До рассылок сервер слал всегда `assistant`; незнакомое значение —
                            // тоже реплика оператора, а не служебное сообщение.
                            role = if (json?.optStringOrNull("role") == ROLE_SYSTEM) ROLE_SYSTEM else "assistant"
                            receiptBroadcast = isBroadcast && json?.opt("author") == ROLE_SYSTEM &&
                                json.opt("isBroadcast") == true && json.isNull("routingEvent")
                            buttons = parseButtons(json?.optJSONArray("buttons"))
                        }
                    )
                }

                "escalation" -> Escalation(
                    triggered = json?.optBoolean("triggered", true) ?: true,
                    reason = json?.optStringOrNull("reason") ?: "unknown",
                )

                "forwarded_to_manager" -> ForwardedToManager(
                    mode = ChatMode.from(json?.optString("mode"), fallback = ChatMode.PendingEscalation),
                )

                "heartbeat" -> Heartbeat

                "error" -> ServerError(
                    code = json?.optStringOrNull("code") ?: "server_error",
                    message = json?.optStringOrNull("message") ?: "Server error",
                )

                "timeout" -> Timeout

                "shutdown" -> Shutdown(json?.optStringOrNull("reason") ?: "server_restart")

                else -> Unknown(raw.name)
            }
        }

        private fun decode(raw: String): JSONObject? =
            if (raw.isEmpty()) null else runCatching { JSONObject(raw) }.getOrNull()

        private fun JSONObject.optStringOrNull(key: String): String? =
            if (isNull(key)) null else optString(key).takeIf { it.isNotEmpty() }
    }
}

/** Ответ менеджера, пришедший в открытый стрим. */
data class ManagerMessage(
    val messageId: Long,
    val text: String,
    val authorName: String?,
) {
    /**
     * Вложения ответа. В ТЕЛЕ класса, а не в конструкторе: `equals`/`copy`/`componentN`
     * data-класса их не видят, и приложение, собранное против 0.3.0, не получает
     * `NoSuchMethodError` на обновлении. Тот же приём, что у полей подтверждения в [Meta].
     */
    var attachments: List<Attachment> = emptyList()
        internal set

    /**
     * `assistant` — реплика оператора; `system` — рассылка бэкенда приложения
     * (`POST /api/v1/mobile/outbound`). В теле класса по той же причине, что [attachments].
     */
    var role: String = "assistant"
        internal set

    /** Кнопки-ссылки (только у рассылки). */
    var buttons: List<MessageButton> = emptyList()
        internal set

    var replyTo: MessageQuote? = null
        internal set
    var reaction: String? = null
        internal set
    var managerReaction: String? = null
        internal set

    /** Рассылка бэкенда приложения — рисуется служебным сообщением, а не репликой оператора. */
    val isBroadcast: Boolean get() = role == ROLE_SYSTEM
    internal var receiptBroadcast = false
}

internal const val ROLE_SYSTEM = "system"

internal const val REACTION_LIMIT = 50

internal fun JSONObject.readReactions(
    id: Long? = (opt("messageId") as? Number)?.toString()?.toLongOrNull(),
): ChatStreamEvent.Reaction? {
    if (id == null || id !in 1L..Int.MAX_VALUE.toLong()) return null
    fun present(key: String): Boolean = has(key) &&
        (isNull(key) || (opt(key) as? String)?.let { it in MessageReactions.allowed } == true)
    val visitor = present("reaction")
    val manager = present("managerReaction")
    if (!visitor && !manager) return null
    return ChatStreamEvent.Reaction(
        id,
        if (visitor) opt("reaction") as? String else null,
        if (manager) opt("managerReaction") as? String else null,
        visitor,
        manager,
    )
}

internal fun JSONObject.readQuote(): MessageQuote? = optJSONObject("replyTo")?.let { quote ->
    val sourceId = (quote.opt("id") as? Number)?.toString()?.toLongOrNull()
        ?.takeIf { it in 1..Int.MAX_VALUE.toLong() } ?: return@let null
    val author = quote.opt("authorKind") as? String
    if (author == null || author !in setOf("user", "manager", "ai", "system")) return@let null
    val text = quote.opt("text") as? String ?: return@let null
    if (text.length > 400) return@let null
    MessageQuote(sourceId, author, text)
}


/** У истории и отдельного события один контракт. Служебные записи не содержат действий. */
internal fun JSONObject.routingMessage(): HistoryMessage? {
    if (opt("role") != ROLE_SYSTEM || opt("authorKind") != ROLE_SYSTEM) return null
    val kind = RoutingEvent.entries.firstOrNull { it.wireName == opt("routingEvent") } ?: return null
    val id = (opt("id") as? Number)?.toString()?.toLongOrNull()
        ?.takeIf { it in 1L..Int.MAX_VALUE.toLong() } ?: return null
    return HistoryMessage(
        id, ROLE_SYSTEM, opt("content") as? String ?: "", ROLE_SYSTEM, null,
        ApiClient.parseTimestamp(opt("createdAt") as? String),
    ).apply { routingEvent = kind }
}
