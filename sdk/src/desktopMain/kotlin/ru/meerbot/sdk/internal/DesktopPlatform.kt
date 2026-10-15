package ru.meerbot.sdk.internal

import ru.meerbot.sdk.network.StoreErrorReporter
import java.util.logging.Level
import java.util.logging.Logger
import javax.swing.SwingUtilities

private val logger: Logger = Logger.getLogger("MeerBot")

internal actual fun platformLog(warn: Boolean, message: String, error: Throwable?) {
    logger.log(if (warn) Level.WARNING else Level.SEVERE, message, error)
}

internal actual fun platformLogInfo(message: String) {
    logger.info(message)
}

/** Главный поток desktop — поток событий Swing: на нём живёт Compose и `Dispatchers.Main`. */
internal actual fun mainThreadExecutor(): MainThreadSerialExecutor = MainThreadSerialExecutor(
    isMainThread = { SwingUtilities.isEventDispatchThread() },
    postToMain = { SwingUtilities.invokeLater(it) },
)

/**
 * Каталога отметок раннего выхода на desktop нет: хранилище даёт хост только в `configure`.
 * Выход до настройки живёт в памяти процесса (`logout_not_persisted` в логе) и применяется
 * первым же `configure` этого процесса.
 */
private val desktopEarlyLogout = EarlyLogoutFile(directory = { null }, onError = StoreErrorReporter.Default)

internal actual fun earlyLogoutFile(): EarlyLogoutFile = desktopEarlyLogout
