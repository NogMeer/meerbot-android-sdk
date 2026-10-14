package ru.meerbot.sdk.internal

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException

/** Расписание фонового опроса: нижняя граница интервала, пауза после сбоев, цикл не рвётся. */
class BackgroundRefreshTest {

    private class Stop : CancellationException("stop")

    @Test
    fun `интервал не короче 30 секунд`() {
        assertEquals(30_000L, backgroundIntervalMs(1))
        assertEquals(30_000L, backgroundIntervalMs(0))
        assertEquals(120_000L, backgroundIntervalMs(120))
    }

    @Test
    fun `после сбоев пауза растёт вдвое до потолка, удача возвращает интервал`() {
        val interval = 120_000L
        assertEquals(interval, nextBackgroundDelayMs(interval, 0))
        assertEquals(240_000L, nextBackgroundDelayMs(interval, 1))
        assertEquals(480_000L, nextBackgroundDelayMs(interval, 2))
        assertEquals(MAX_BACKGROUND_BACKOFF_MS, nextBackgroundDelayMs(interval, 5))
        assertEquals(MAX_BACKGROUND_BACKOFF_MS, nextBackgroundDelayMs(interval, 1_000))
        // Интервал хоста больше потолка — он и есть потолок.
        assertEquals(3_600_000L, nextBackgroundDelayMs(3_600_000L, 3))
    }

    @Test
    fun `тик сразу, сбой — в лог и следующая попытка по расписанию`() {
        val results = ArrayDeque(listOf<Throwable?>(null, IOException("net"), IOException("net"), null))
        val sleeps = ArrayList<Long>()
        val failures = ArrayList<Int>()
        var ticks = 0

        runBlocking {
            try {
                runBackgroundRefresh(
                    intervalMs = 60_000L,
                    tick = {
                        ticks++
                        results.removeFirst()
                    },
                    onFailure = { _, n -> failures += n },
                    sleep = {
                        sleeps += it
                        if (results.isEmpty()) throw Stop()
                    },
                )
            } catch (_: Stop) {
            }
        }

        assertEquals(4, ticks)
        assertEquals(listOf(1, 2), failures)
        assertEquals(listOf(60_000L, 120_000L, 240_000L, 60_000L), sleeps)
    }
}
