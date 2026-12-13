package ru.meerbot.sdk.state

/** Для старых ссылок id может отсутствовать. Служебные payload и ответы остаются на сервере. */
data class MessageButton(
    val text: String,
    val url: String = "",
    val id: String? = null,
    val type: String = "link",
    val scale: String? = null,
    val value: Int? = null,
) {
    val scores: List<Int> get() = if (scale == "thumbs") listOf(1, 5) else (1..5).toList()

    companion object {
        const val MAX_COUNT = 6
    }
}

data class QuickReply(val id: String, val text: String)
