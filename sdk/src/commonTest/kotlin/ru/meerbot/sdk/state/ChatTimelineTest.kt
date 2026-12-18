package ru.meerbot.sdk.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import ru.meerbot.sdk.state.SpeakerNotice.Bot
import ru.meerbot.sdk.state.SpeakerNotice.Manager

class ChatTimelineTest {
    private val bot = ChatMessage(id = "a", role = "assistant", author = "ai", content = "A")
    private val human = ChatMessage(id = "b", role = "assistant", author = "manager", authorName = "Анна", content = "B")
    private val user = ChatMessage(id = "c", role = "user", content = "C")
    private val system = ChatMessage(id = "d", role = "system", author = "system", content = "D")
    private val placeholder = bot.copy(id = "typing", content = "", streaming = true)

    private fun marker(id: String, kind: RoutingEvent) =
        ChatMessage(id = id, role = "system", author = "system", content = "srv", routingEvent = kind, serverId = 1)

    /** Лента в порядке показа: плашки и id видимых сообщений. */
    private fun flat(timeline: ChatTimeline): List<Any> = timeline.rows.flatMap { row ->
        row.before + listOfNotNull(row.message.id.takeIf { row.showsMessage }) + row.after
    }

    private fun rows(messages: List<ChatMessage>, mode: ChatMode, hasOlder: Boolean = false): List<Any> {
        val timeline = ChatTimeline(messages, mode, hasOlder)
        // Строка на сообщение: индексы ленты совпадают с индексами `messages`.
        assertEquals(messages.map { it.id }, timeline.rows.map { it.message.id })
        return flat(timeline)
    }

    @Test
    fun marksBothDirectionsOnceAndRespectsPageBoundaries() {
        val messages = listOf(bot, human, user, system, human.copy(id = "e"), bot.copy(id = "f"), human.copy(id = "g"))
        assertEquals(listOf("a", Manager, "b", "c", "d", "e", Bot, "f", Manager, "g"), rows(messages, ChatMode.Human))
        assertEquals(listOf("b", "c", "d", "e", Bot, "f", Manager, "g"), rows(messages.drop(1), ChatMode.Closed, hasOlder = true))
        assertEquals(listOf("a"), rows(listOf(bot), ChatMode.Ai))
        assertEquals(emptyList<Any>(), rows(emptyList(), ChatMode.Ai))
    }

    @Test
    fun showsTheLiveSwitchUntilAReplyArrives() {
        // Заготовка стрима вне режима ИИ остаётся на экране, но сменой не считается.
        assertEquals(listOf("c", "typing"), rows(listOf(user, placeholder), ChatMode.PendingEscalation))
        assertEquals(listOf("c", Manager, "typing"), rows(listOf(user, placeholder), ChatMode.Human))
        assertEquals(listOf("c", "typing", Manager, "b"), rows(listOf(user, placeholder, human), ChatMode.Human))
        assertEquals(listOf(Manager, "b", Bot), rows(listOf(human), ChatMode.Ai))
        assertEquals(listOf(Manager, "b", Bot, "typing"), rows(listOf(human, placeholder), ChatMode.Ai))
        assertEquals(listOf(Manager, "b", Bot, "a"), rows(listOf(human, bot), ChatMode.Ai))
        assertEquals(listOf(Manager, "b"), rows(listOf(human), ChatMode.Closed))
        assertEquals(listOf(Manager, "b"), rows(listOf(human), ChatMode.PendingEscalation))
        assertEquals(emptyList<Any>(), rows(emptyList(), ChatMode.Human))
    }

    @Test
    fun observedManagerCanHandBackWithoutWriting() {
        val messages = listOf(bot, user)
        val joined = ChatTimeline(messages, ChatMode.Human, false)
        assertEquals(ChatTimeline.Join("c"), joined.liveJoin)
        fun notices(source: List<ChatMessage>) = flat(ChatTimeline(source, ChatMode.Ai, false, joined.liveJoin))
            .filterIsInstance<SpeakerNotice>()
        assertEquals(listOf(Manager, Bot), notices(messages))
        assertEquals(listOf(Manager, Bot), notices(messages + bot.copy(id = "answer")))
        assertEquals(listOf(Manager, Bot), notices(messages + human + bot.copy(id = "answer")))
        assertEquals(emptyList<SpeakerNotice>(), notices(listOf(bot)))
        assertNull(ChatTimeline(messages + human, ChatMode.Human, false).liveJoin)
    }

    @Test
    fun serverMarkersReplaceInferenceAndNeverRepeat() {
        val joined = marker("m1", RoutingEvent.ManagerJoined)
        val resumed = marker("m2", RoutingEvent.AiResumed)
        // Маркер — единственная плашка: ни выведенной перед ответом менеджера, ни живой на хвосте.
        assertEquals(listOf("c", Manager, "b", Bot, "a"), rows(listOf(user, joined, human, resumed, bot), ChatMode.Ai))
        assertEquals(listOf("c", Manager), rows(listOf(user, joined), ChatMode.Human))
        assertEquals(listOf("a", "b", Bot), rows(listOf(bot, human, resumed), ChatMode.Ai, hasOlder = true))
        // Повтор той же смены подряд — пустая строка, сообщение-маркер текстом не рисуется.
        val repeated = ChatTimeline(listOf(joined, joined.copy(id = "m3"), human), ChatMode.Human, false)
        assertEquals(listOf(Manager, "b"), flat(repeated))
        assertEquals(listOf(false, false, true), repeated.rows.map { it.showsMessage })
        assertNull(repeated.liveJoin)
    }

    private val noticeTexts = listOf(
        "Разговор с менеджером завершён — снова на связи AI-ассистент. Если появятся вопросы, пишите.",
        "Менеджер давно не отвечал — снова на связи AI-ассистент. Если нужен человек, напишите «позови человека».",
    )

    @Test
    fun legacyBotReturnNoticeBecomesASinglePill() {
        for (text in noticeTexts) {
            val notice = bot.copy(id = "n", content = "  $text\n", serverId = 9)
            // После менеджера — плашка вместо пузыря; строка остаётся (ключ и индекс те же).
            val timeline = ChatTimeline(listOf(human, notice, user, bot), ChatMode.Ai, false)
            assertEquals(listOf(Manager, "b", Bot, "c", "a"), flat(timeline))
            assertEquals(listOf("b", "n", "c", "a"), timeline.rows.map { it.message.id })
            assertEquals(false, timeline.rows[1].showsMessage)
            // Поток пометил его безымянным менеджером — всё равно служебный ответ.
            assertEquals(listOf(Manager, "b", Bot), rows(listOf(human, notice.copy(author = "manager")), ChatMode.Ai))
            // Менеджера перед ним не было — ни плашки, ни пузыря.
            assertEquals(listOf("c"), rows(listOf(user, notice), ChatMode.Ai))
            assertEquals(emptyList<Any>(), rows(listOf(notice.copy(author = "manager")), ChatMode.Ai))
            // Начало страницы неизвестно — текст сам говорит о смене.
            assertEquals(listOf(Bot), rows(listOf(notice), ChatMode.Ai, hasOlder = true))
            // Похожие, но не служебные сообщения остаются пузырями.
            val file = Attachment("file", "document", "text/plain", "logs.txt", 10)
            assertEquals(listOf(Manager, "b", Bot, "n"), rows(listOf(human, notice.copy(attachments = listOf(file))), ChatMode.Ai))
            assertEquals(listOf("c", "d", "a"), rows(listOf(
                user.copy(content = text), system.copy(content = text), bot.copy(content = "$text Ещё вопрос?"),
            ), ChatMode.Ai))
            assertEquals(listOf(Manager, "b"), rows(listOf(human.copy(content = text)), ChatMode.Human))
            assertEquals(listOf(Manager, "b", Bot, "n"), rows(listOf(human, notice.copy(streaming = true)), ChatMode.Ai))
        }
    }

    @Test
    fun botReturnNoticeAndServerMarkerShowOneSwitch() {
        val joined = marker("m1", RoutingEvent.ManagerJoined)
        val resumed = marker("m2", RoutingEvent.AiResumed)
        for (text in noticeTexts) {
            val notice = bot.copy(id = "n", content = text)
            // Маркер до или после служебного ответа — одна плашка.
            assertEquals(listOf(Manager, "b", Bot, "a"), rows(listOf(joined, human, resumed, notice, bot), ChatMode.Ai))
            assertEquals(listOf(Manager, "b", Bot, "a"), rows(listOf(joined, human, notice, resumed, bot), ChatMode.Ai))
            // Старый служебный ответ без маркера в ленте с маркерами — тоже плашка, но только после менеджера.
            assertEquals(listOf("b", Bot, "c", Manager), rows(listOf(human, notice, user, joined), ChatMode.Human))
            assertEquals(listOf("c", Manager), rows(listOf(user, notice, joined), ChatMode.Human))
        }
    }

    @Test
    fun deliveryMarkFollowsServerConfirmationAndRead() {
        assertEquals(DeliveryMark.Sending, user.deliveryMark)
        assertEquals(DeliveryMark.Delivered, user.copy(serverId = 5).deliveryMark)
        assertEquals(DeliveryMark.Read, user.copy(serverId = 5, readBySupport = true).deliveryMark)
        assertNull(user.copy(failed = true).deliveryMark)
        assertNull(user.copy(serverId = 5, failed = true).deliveryMark)
        assertNull(human.copy(serverId = 5).deliveryMark)
        assertNull(system.deliveryMark)
    }
}
