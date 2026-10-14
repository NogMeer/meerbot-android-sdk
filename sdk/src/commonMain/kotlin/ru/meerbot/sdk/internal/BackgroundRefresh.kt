package ru.meerbot.sdk.internal

import kotlinx.coroutines.delay

/** Нижняя граница интервала фонового опроса: чаще — только трафик и нагрузка на сервер. */
internal const val MIN_BACKGROUND_INTERVAL_SECONDS = 30

/** Потолок паузы после серии сбоев (если интервал хоста не больше). */
internal const val MAX_BACKGROUND_BACKOFF_MS = 15 * 60 * 1000L

/** Интервал хоста, приведённый к нижней границе. */
internal fun backgroundIntervalMs(intervalSeconds: Int): Long =
    maxOf(intervalSeconds, MIN_BACKGROUND_INTERVAL_SECONDS) * 1000L

/**
 * Пауза до следующего тика: после удачи — интервал; после [failures] сбоев подряд — интервал,
 * удвоенный на каждый сбой, но не больше [MAX_BACKGROUND_BACKOFF_MS] (или интервала, если он
 * сам больше). Внеочередных повторов нет: следующая попытка — по расписанию.
 */
internal fun nextBackgroundDelayMs(intervalMs: Long, failures: Int): Long {
    if (failures <= 0) return intervalMs
    val cap = maxOf(intervalMs, MAX_BACKGROUND_BACKOFF_MS)
    val factor = 1L shl minOf(failures, 10)
    return minOf(intervalMs * factor, cap)
}

/**
 * Цикл фонового опроса: тик сразу, затем по расписанию. Сбой тика — код в лог (байты и тексты
 * переписки туда не попадают), цикл продолжается. Отмена — отменой корутины.
 *
 * @param tick `null` — тик удался или пропущен (переписки нет, экран открыт); иначе — ошибка.
 */
internal suspend fun runBackgroundRefresh(
    intervalMs: Long,
    tick: suspend () -> Throwable?,
    onFailure: (error: Throwable, failures: Int) -> Unit = { error, failures ->
        SdkLog.warn("background_refresh_failed: attempt=$failures", error)
    },
    sleep: suspend (Long) -> Unit = { delay(it) },
) {
    var failures = 0
    while (true) {
        val error = tick()
        if (error == null) {
            failures = 0
        } else {
            failures++
            onFailure(error, failures)
        }
        sleep(nextBackgroundDelayMs(intervalMs, failures))
    }
}
