package ru.meerbot.sdk.internal

/**
 * Лог SDK. Сообщения — машинные коды для поиска в логах хоста; байты, токены и тексты
 * переписки сюда не пишутся.
 *
 * Android — logcat с тегом `MeerBot`; desktop — `java.util.logging`, логгер `MeerBot`
 * (у упакованного JVM-приложения консоли нет, хост сам направляет JUL куда нужно).
 */
internal object SdkLog {
    /** Решения без ошибки, по которым хост разбирает «почему не пришло» (не на каждый тик). */
    fun info(message: String) = platformLogInfo(message)

    fun warn(message: String, error: Throwable? = null) = platformLog(warn = true, message, error)

    fun error(message: String, error: Throwable? = null) = platformLog(warn = false, message, error)
}

/** `warn = false` — уровень ошибки. */
internal expect fun platformLog(warn: Boolean, message: String, error: Throwable?)

internal expect fun platformLogInfo(message: String)
