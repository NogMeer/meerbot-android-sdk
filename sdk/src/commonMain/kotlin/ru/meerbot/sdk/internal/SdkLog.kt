package ru.meerbot.sdk.internal

/**
 * Лог SDK. Сообщения — машинные коды для поиска в логах хоста; байты, токены и тексты
 * переписки сюда не пишутся.
 *
 * Android — logcat с тегом `MeerBot`; desktop — `java.util.logging`, логгер `MeerBot`
 * (у упакованного JVM-приложения консоли нет, хост сам направляет JUL куда нужно).
 */
internal object SdkLog {
    fun warn(message: String, error: Throwable? = null) = platformLog(warn = true, message, error)

    fun error(message: String, error: Throwable? = null) = platformLog(warn = false, message, error)
}

/** `warn = false` — уровень ошибки. */
internal expect fun platformLog(warn: Boolean, message: String, error: Throwable?)
