package ru.meerbot.sdk.state

/** Отметка у своего сообщения: часы → ✓ → ✓✓. У недоставленного (`failed`) отметки нет. */
internal enum class DeliveryMark { Sending, Delivered, Read }

internal val ChatMessage.deliveryMark: DeliveryMark?
    get() = when {
        role != "user" || failed -> null
        readBySupport -> DeliveryMark.Read
        serverId != null -> DeliveryMark.Delivered
        else -> DeliveryMark.Sending
    }

/** Плашка смены собеседника в ленте. */
internal enum class SpeakerNotice { Manager, Bot }

/**
 * Строка ленты привязана к сообщению один к одному: индексы `ChatState.messages` остаются
 * индексами списка (на них держатся доскролл, сдвиг под клавиатуру и квитанции видимости).
 * Плашки рисуются внутри строки — [before] над сообщением, [after] под ним. Серверный маркер
 * смены ([ChatMessage.routingEvent]) сам по себе не рисуется ([showsMessage] = `false`): его
 * плашка лежит в [before], а повтор той же смены подряд — пустая строка.
 */
internal data class TimelineRow(
    val message: ChatMessage,
    val before: List<SpeakerNotice> = emptyList(),
    val showsMessage: Boolean = true,
    val after: List<SpeakerNotice> = emptyList(),
)

/**
 * Плашки «менеджер подключён» / «снова бот».
 *
 * Есть в загруженной ленте серверные маркеры — источник правды только они: выводить смену из
 * авторов ответов поверх маркеров значило бы показать одну смену дважды. Нет маркеров (старый
 * сервер или переписка до их появления) — смена восстанавливается по авторам ответов в
 * хронологическом порядке, а [mode] описывает только живой конец ленты.
 *
 * [observedJoin] — момент перехода в `human`, замеченный этим открытым экраном: менеджер может
 * вернуть диалог боту, не написав ни слова, и по ответам такую смену не восстановить.
 */
internal class ChatTimeline(
    messages: List<ChatMessage>,
    mode: ChatMode,
    hasOlder: Boolean,
    observedJoin: Join? = null,
) {
    /** Переход в `human` случился после сообщения [after] (`null` — до первого). */
    data class Join(val after: String?)

    /** Не `null`, пока лента в `human`, а ответа менеджера после смены ещё нет. */
    val liveJoin: Join?
    val rows: List<TimelineRow>

    init {
        if (messages.any { it.routingEvent != null }) {
            // [last] — последняя плашка (повтор той же смены подряд не рисуем), [speaker] — кто
            // отвечал последним: служебный ответ «снова бот» без менеджера перед ним — не смена.
            var last: SpeakerNotice? = null
            var speaker = if (hasOlder) null else SpeakerNotice.Bot
            rows = messages.map { message ->
                val kind = message.routingEvent?.notice
                when {
                    kind != null -> {
                        val repeated = kind == last
                        last = kind
                        speaker = kind
                        TimelineRow(message, before = if (repeated) emptyList() else listOf(kind), showsMessage = false)
                    }
                    message.isBotReturnNotice -> {
                        val shown = speaker != SpeakerNotice.Bot && last != SpeakerNotice.Bot
                        last = SpeakerNotice.Bot
                        speaker = SpeakerNotice.Bot
                        TimelineRow(message, before = if (shown) listOf(SpeakerNotice.Bot) else emptyList(), showsMessage = false)
                    }
                    else -> {
                        if (message.role == "assistant" && !message.isEmptyPlaceholder) {
                            speaker = if (message.author == "manager") SpeakerNotice.Manager else SpeakerNotice.Bot
                        }
                        TimelineRow(message)
                    }
                }
            }
            liveJoin = null
        } else {
            val before = messages.map { mutableListOf<SpeakerNotice>() }
            val after = messages.map { mutableListOf<SpeakerNotice>() }
            // Неполная страница может начинаться посреди разговора с менеджером.
            var previous = if (hasOlder) null else SpeakerNotice.Bot
            val silentJoin = observedJoin.takeIf { mode == ChatMode.Ai }
            var lastShown = -1
            fun restoreJoin(afterId: String?, into: MutableList<SpeakerNotice>) {
                if (silentJoin != null && silentJoin.after == afterId && previous != SpeakerNotice.Manager) {
                    into.add(SpeakerNotice.Manager)
                    previous = SpeakerNotice.Manager
                }
            }
            if (messages.isNotEmpty()) restoreJoin(null, before[0])
            val hidden = BooleanArray(messages.size)
            messages.forEachIndexed { index, message ->
                // Заготовка стрима вне режима ИИ — не ответ бота и не смена собеседника.
                if (message.isEmptyPlaceholder && mode != ChatMode.Ai) return@forEachIndexed
                if (message.isBotReturnNotice) {
                    // Служебный ответ сервера — сама смена: пузырь не рисуем, плашку — только
                    // если перед ним был менеджер (или начало страницы неизвестно).
                    hidden[index] = true
                    if (previous != SpeakerNotice.Bot) before[index].add(SpeakerNotice.Bot)
                    previous = SpeakerNotice.Bot
                } else if (message.role == "assistant") {
                    val current = if (message.author == "manager") SpeakerNotice.Manager else SpeakerNotice.Bot
                    if (previous != null && previous != current) before[index].add(current)
                    previous = current
                }
                lastShown = index
                restoreJoin(message.id, after[index])
            }
            liveJoin = if (mode == ChatMode.Human && previous != SpeakerNotice.Manager) {
                Join(messages.getOrNull(lastShown)?.id)
            } else null
            val tail = when {
                liveJoin != null -> SpeakerNotice.Manager
                mode == ChatMode.Ai && previous == SpeakerNotice.Manager -> SpeakerNotice.Bot
                else -> null
            }
            // Живая плашка — под последним показанным сообщением; ленты нет — некуда.
            if (tail != null && lastShown >= 0) after[lastShown].add(tail)
            rows = messages.mapIndexed { index, message -> TimelineRow(message, before[index], !hidden[index], after[index]) }
        }
    }
}

private val RoutingEvent.notice: SpeakerNotice
    get() = when (this) {
        RoutingEvent.ManagerJoined -> SpeakerNotice.Manager
        RoutingEvent.AiResumed -> SpeakerNotice.Bot
    }

private val ChatMessage.isEmptyPlaceholder: Boolean
    get() = role == "assistant" && streaming && content.isEmpty() && attachments.isEmpty() && buttons.isEmpty()

/**
 * Служебные ответы мобильного API о возврате к ИИ (`/close` менеджера и таймаут молчания). В
 * истории это обычные ответы, поток может пометить их безымянным менеджером. Распознаём только
 * два полных текста без вложений и кнопок — любое другое сообщение остаётся пузырём.
 */
internal val ChatMessage.isBotReturnNotice: Boolean
    get() = role == "assistant" && authorName == null && !streaming && !failed &&
        attachments.isEmpty() && buttons.isEmpty() && content.trim() in BOT_RETURN_NOTICES

private val BOT_RETURN_NOTICES = setOf(
    "Разговор с менеджером завершён — снова на связи AI-ассистент. Если появятся вопросы, пишите.",
    // Пишет и нынешний сервер: src/server/lib/conversations/client-no-reply.ts, MOBILE_NOTICE.
    "Менеджер давно не отвечал — снова на связи AI-ассистент. Если нужен человек, напишите «позови человека».",
)
