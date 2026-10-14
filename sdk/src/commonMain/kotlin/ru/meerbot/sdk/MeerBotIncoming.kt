package ru.meerbot.sdk

/**
 * Новое входящее сообщение поддержки, пришедшее, пока экран чата ЗАКРЫТ (`MeerBot.incomingMessages`).
 *
 * Хост показывает по нему своё уведомление (на desktop — системное, на Android — если пуш
 * обработан, но хочется баннер в приложении). Событие приходит один раз на сообщение: SDK
 * помнит, какие входящие уже видел, и повторный `refresh()` / фоновый опрос его не повторит.
 *
 * @property id серверный id сообщения (растёт со временем; тот же, что `ChatMessage.serverId`).
 * @property preview текст для уведомления — не длиннее [PREVIEW_MAX_LENGTH] символов (длиннее —
 *   обрезан с `…`). Сообщение без текста (только вложения) — пустая строка, см. [attachmentCount].
 * @property author кто ответил: живой оператор или ассистент (ИИ).
 * @property authorName подпись оператора, если она есть.
 * @property timestampMs время сообщения на сервере (epoch ms).
 * @property attachmentCount сколько вложений у сообщения.
 */
data class MeerBotIncoming(
    val id: Long,
    val preview: String,
    val author: Author,
    val authorName: String?,
    val timestampMs: Long,
    val attachmentCount: Int,
) {
    enum class Author { Operator, Assistant }

    companion object {
        /** Потолок длины [preview]. */
        const val PREVIEW_MAX_LENGTH = 200
    }
}
