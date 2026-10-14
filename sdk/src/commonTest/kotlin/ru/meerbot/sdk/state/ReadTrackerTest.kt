package ru.meerbot.sdk.state

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.meerbot.sdk.MeerBotIncoming

/**
 * Прочитанное, непрочитанные и события новых входящих — чистая логика без сети.
 * События собираются из потока с буфером повтора: подписка в тесте не нужна.
 */
class ReadTrackerTest {

    private val markers = InMemoryReadMarkers()
    private val unread = MutableStateFlow(0)
    private val events = MutableSharedFlow<MeerBotIncoming>(replay = 100)
    private val tracker = ReadTracker(markers, unread, events)

    private fun user(id: Long?, text: String = "вопрос") =
        ChatMessage(id = "u$id-$text", role = "user", content = text, serverId = id)

    private fun manager(id: Long, text: String = "ответ $id") = ChatMessage(
        id = "srv-$id", role = "assistant", author = "manager", authorName = "Анна",
        content = text, serverId = id, timestamp = 1_000L * id,
    )

    private fun ai(id: Long?, streaming: Boolean = false) =
        ChatMessage(id = "a$id", role = "assistant", author = "ai", content = "ии", serverId = id, streaming = streaming)

    private val emitted: List<Long> get() = events.replayCache.map { it.id }

    // ─── Выбор позиции прокрутки ──────────────────────────────────────────────────────────

    @Test
    fun `без отметки лента открывается на последнем сообщении`() {
        val feed = listOf(user(1), manager(2), manager(3))
        assertEquals(-1, firstUnreadIndex(feed, null))
        assertEquals(2, initialScrollIndex(feed, null))
    }

    @Test
    fun `первое непрочитанное — первое входящее новее отметки, строки пользователя не в счёт`() {
        val feed = listOf(manager(2), user(3), user(4), manager(5), manager(6))
        assertEquals(3, firstUnreadIndex(feed, 2))
        assertEquals(3, initialScrollIndex(feed, 2))
    }

    @Test
    fun `стримящийся ответ и строка без серверного id непрочитанным не считаются`() {
        val feed = listOf(manager(2), ai(null), ai(9, streaming = true))
        assertEquals(-1, firstUnreadIndex(feed, 2))
        assertEquals(2, initialScrollIndex(feed, 2))
    }

    @Test
    fun `всё прочитано — последнее сообщение, пустая лента — некуда`() {
        assertEquals(1, initialScrollIndex(listOf(manager(2), user(3)), 2))
        assertEquals(-1, initialScrollIndex(emptyList(), 2))
    }

    // ─── Точка отсчёта ────────────────────────────────────────────────────────────────────

    @Test
    fun `первая серверная лента — точка отсчёта, событий нет`() {
        tracker.observe(listOf(manager(4), manager(7)), visible = false, conversationKnown = false)

        assertEquals(7L, markers.lastReadId)
        assertEquals(7L, markers.lastSeenId)
        assertEquals(0, unread.value)
        assertTrue(emitted.isEmpty())
        assertTrue(markers.hasConversation)
    }

    @Test
    fun `лента только из локальных строк отсчёта не заводит и переписки не отмечает`() {
        tracker.observe(listOf(user(null)), visible = false, conversationKnown = false)

        assertNull(markers.lastReadId)
        assertFalse(markers.hasConversation)
    }

    @Test
    fun `диалог, названный сервером, отмечает переписку и без серверных строк`() {
        tracker.observe(listOf(user(null)), visible = true, conversationKnown = true)

        assertTrue(markers.hasConversation)
    }

    // ─── Закрытый экран: события и счётчик ────────────────────────────────────────────────

    @Test
    fun `новые входящие при закрытом экране — событие по разу и счётчик`() {
        markers.lastReadId = 3
        markers.lastSeenId = 3
        val feed = listOf(manager(3), user(4), manager(6, "второй"), manager(5, "первый"))

        tracker.observe(feed, visible = false, conversationKnown = true)
        tracker.observe(feed, visible = false, conversationKnown = true)

        assertEquals(listOf(5L, 6L), emitted)
        assertEquals(2, unread.value)
        assertEquals(6L, markers.lastSeenId)
        assertEquals(3L, markers.lastReadId)
        val first = events.replayCache.first()
        assertEquals("первый", first.preview)
        assertEquals(MeerBotIncoming.Author.Operator, first.author)
        assertEquals("Анна", first.authorName)
        assertEquals(5_000L, first.timestampMs)
    }

    @Test
    fun `после перезапуска увиденное не повторяется, но остаётся непрочитанным`() {
        markers.lastReadId = 3
        markers.lastSeenId = 3
        tracker.observe(listOf(manager(5)), visible = false, conversationKnown = true)

        // Новый процесс: тот же store отметок, новый трекер, лента пришла заново.
        val restartedEvents = MutableSharedFlow<MeerBotIncoming>(replay = 100)
        val restartedUnread = MutableStateFlow(0)
        val restarted = ReadTracker(markers, restartedUnread, restartedEvents)
        restarted.observe(listOf(manager(5), manager(8)), visible = false, conversationKnown = true)

        assertEquals(listOf(8L), restartedEvents.replayCache.map { it.id })
        assertEquals(2, restartedUnread.value)
    }

    @Test
    fun `ответ ассистента — автор Assistant`() {
        markers.lastReadId = 1
        tracker.observe(listOf(ai(2)), visible = false, conversationKnown = true)

        assertEquals(MeerBotIncoming.Author.Assistant, events.replayCache.single().author)
    }

    // ─── Открытый экран ───────────────────────────────────────────────────────────────────

    @Test
    fun `открытый экран событий не шлёт и отмечает ленту прочитанной`() {
        markers.lastReadId = 3
        markers.lastSeenId = 3

        tracker.observe(listOf(manager(3), manager(9)), visible = true, conversationKnown = true)

        assertTrue(emitted.isEmpty())
        assertEquals(0, unread.value)
        assertEquals(9L, markers.lastReadId)
        assertEquals(9L, markers.lastSeenId)
    }

    @Test
    fun `открытие экрана обнуляет счётчик и запоминает прежнюю отметку для прокрутки`() {
        markers.lastReadId = 3
        markers.lastSeenId = 3
        val feed = listOf(manager(3), manager(5), manager(6))
        tracker.observe(feed, visible = false, conversationKnown = true)
        assertEquals(2, unread.value)

        tracker.onScreenOpened(feed, conversationKnown = true)

        assertEquals(0, unread.value)
        assertEquals(3L, tracker.openAnchor.value)
        assertEquals(6L, markers.lastReadId)
        assertEquals(1, firstUnreadIndex(feed, tracker.openAnchor.value))
    }

    @Test
    fun `смена пользователя стирает отметки и счётчик`() {
        markers.lastReadId = 3
        tracker.observe(listOf(manager(5)), visible = false, conversationKnown = true)
        tracker.onScreenOpened(listOf(manager(5)), conversationKnown = true)

        tracker.reset()

        assertNull(markers.lastReadId)
        assertNull(markers.lastSeenId)
        assertFalse(markers.hasConversation)
        assertNull(tracker.openAnchor.value)
        assertEquals(0, unread.value)
    }

    // ─── Превью ───────────────────────────────────────────────────────────────────────────

    @Test
    fun `превью не длиннее 200 символов, пробелы схлопнуты`() {
        assertEquals("а б в", previewOf("  а\n\n б\tв "))
        val long = previewOf("я".repeat(500))
        assertEquals(MeerBotIncoming.PREVIEW_MAX_LENGTH, long.length)
        assertTrue(long.endsWith("…"))
    }

    @Test
    fun `превью не рвёт суррогатную пару`() {
        val text = "a".repeat(198) + "😀" + "b".repeat(10)
        val preview = previewOf(text)
        assertTrue(preview.length <= MeerBotIncoming.PREVIEW_MAX_LENGTH)
        assertFalse(Character.isHighSurrogate(preview[preview.length - 2]))
    }
}
