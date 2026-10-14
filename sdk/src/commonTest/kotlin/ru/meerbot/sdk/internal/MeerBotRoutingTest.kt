package ru.meerbot.sdk.internal

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Публичные методы синглтона идут через очередь главного потока, а не меняют состояние на
 * потоке вызывающего. Очередь здесь — список: вызов «с фонового потока» только ставит блок, и
 * тест применяет блоки сам, по одному. Уберите маршрутизацию в `MeerBotCore` (общая логика
 * Android- и desktop-`MeerBot`) — блоков в списке не станет, и тест упадёт.
 */
class MeerBotRoutingTest {

    private val posted = ArrayList<Runnable>()

    @Before
    fun setUp() {
        MeerBotCore.executorOverride = MainThreadSerialExecutor(
            isMainThread = { false },
            postToMain = { posted += it },
        )
    }

    @After
    fun tearDown() {
        posted.clear()
        MeerBotCore.reset()
        posted.forEach { it.run() }
        posted.clear()
        MeerBotCore.executorOverride = null
    }

    @Test
    fun `identify с фонового потока применяется только в очереди`() {
        MeerBotCore.identify("token-A")

        assertNull(MeerBotCore.pendingIdentityTokenForTests)
        assertEquals(1, posted.size)

        posted.removeAt(0).run()

        assertEquals("token-A", MeerBotCore.pendingIdentityTokenForTests)
    }

    @Test
    fun `вход, выход, вход и сброс применяются в порядке вызова`() {
        MeerBotCore.identify("token-A")
        MeerBotCore.identify(null)
        MeerBotCore.identify("token-B")
        MeerBotCore.reset()

        assertEquals(4, posted.size)
        assertNull(MeerBotCore.pendingIdentityTokenForTests)

        posted[0].run()
        assertEquals("token-A", MeerBotCore.pendingIdentityTokenForTests)
        posted[1].run()
        assertNull(MeerBotCore.pendingIdentityTokenForTests)
        posted[2].run()
        assertEquals("token-B", MeerBotCore.pendingIdentityTokenForTests)
        posted[3].run()
        assertNull(MeerBotCore.pendingIdentityTokenForTests)
    }

    @Test
    fun `preconnect идёт через очередь`() {
        MeerBotCore.preconnect()

        assertEquals(1, posted.size)
        assertTrue(MeerBotCore.chatController() == null)
    }
}
