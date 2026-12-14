package ru.meerbot.sdk.state

/**
 * Кнопка-ссылка в сообщении. Приходит только у рассылки бэкенда приложения
 * (`POST /api/v1/mobile/outbound`): поле `buttons` в истории и в SSE-событии `manager_message`.
 * Контракт совпадает с iOS `MessageButton`.
 *
 * @property url https-ссылка или ссылка со схемой приложения (`myapp://…`) — какие схемы
 *   допустимы, решает сервер по настройке приложения в кабинете.
 */
data class MessageButton(
    val text: String,
    val url: String,
) {
    companion object {
        /** Сколько кнопок рисует SDK — столько же принимает сервер. */
        const val MAX_COUNT = 3
    }
}
