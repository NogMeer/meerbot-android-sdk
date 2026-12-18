package ru.meerbot.sdk.ui

import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.foundation.clickable
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.takeOrElse
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import org.jetbrains.compose.resources.stringResource
import ru.meerbot.sdk.resources.*

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.meerbot.sdk.state.ChatController
import ru.meerbot.sdk.state.ChatMessage
import ru.meerbot.sdk.state.MessageButton
import ru.meerbot.sdk.internal.MeerBotCore
import ru.meerbot.sdk.internal.SdkLog
import ru.meerbot.sdk.state.ChatMode
import ru.meerbot.sdk.state.OutgoingAttachment
import ru.meerbot.sdk.state.ChatTimeline
import ru.meerbot.sdk.state.DeliveryMark
import ru.meerbot.sdk.state.SpeakerNotice
import ru.meerbot.sdk.state.deliveryMark
import ru.meerbot.sdk.state.firstUnreadIndex
import ru.meerbot.sdk.state.initialScrollIndex

/**
 * Экран чата. Контракт совпадает с iOS ChatView.
 *
 * Цвета берутся только из [MaterialTheme.colorScheme] — тема хост-приложения (в том числе
 * тёмная и Material You) применяется автоматически, литеральных цветов в файле нет.
 */
@Composable
fun ChatScreen(
    controller: ChatController,
    modifier: Modifier = Modifier,
    title: String? = null,
    primaryColor: Color? = null,
    onClose: (() -> Unit)? = null,
    /**
     * Показывать ли шапку экрана (заголовок + крестик).
     *
     * `false` — когда чат открыт как вкладка хоста: там свой заголовок уже есть в его
     * навигации, и вторая полоса с тем же словом занимает высоту ни за чем. По умолчанию
     * шапка на месте: SDK чаще открывают модально, и без неё экран остаётся без названия
     * и без выхода.
     */
    showHeader: Boolean = true,
) {
    val state by controller.state.collectAsState()
    val listState = rememberLazyListState()
    val accent = primaryColor ?: MaterialTheme.colorScheme.primary
    val listDescription = stringResource(Res.string.meerbot_messages_list)

    // ─── Уведомления ──────────────────────────────────────────────────────────────────────
    // Android показывает их системным Toast, desktop — плашкой поверх ленты (PlatformNotice).
    var notice by remember { mutableStateOf<Notice?>(null) }
    val notify: (Notice) -> Unit = remember { { notice = it } }

    // ─── Вложения композера ───────────────────────────────────────────────────────────────
    val chatScope = rememberCoroutineScope()
    // Выбранные, но ещё не отправленные файлы. `remember`, а не `rememberSaveable`: Uri из
    // пикера действителен, пока живёт процесс; при пересоздании экрана выбор проще повторить,
    // чем восстанавливать разрешение на Uri.
    var pending by remember { mutableStateOf<List<PendingAttachment>>(emptyList()) }
    val limitToast = stringResource(Res.string.meerbot_attach_limit, ChatController.MAX_ATTACHMENTS)
    val readFailedToast = stringResource(Res.string.meerbot_attach_read_failed)

    fun addPicked(picked: List<PendingAttachment>) {
        if (picked.isEmpty()) return
        val remaining = ChatController.MAX_ATTACHMENTS - pending.size
        if (remaining <= 0) {
            notify(Notice(limitToast, long = false))
            return
        }
        pending = pending + picked.take(remaining)
        // Выбрали больше, чем влезает — честно говорим, а не отбрасываем молча.
        if (picked.size > remaining) notify(Notice(limitToast, long = false))
    }

    // Android: Photo Picker (картинки и видео без разрешений) и системный выбор документа.
    // Desktop: java.awt.FileDialog. Оба — только по нажатию скрепки.
    val pickers = rememberAttachmentPickers(ChatController.MAX_ATTACHMENTS) { addPicked(it) }

    fun submit() {
        val text = state.draft
        val picks = pending.toList()
        if (picks.isEmpty()) {
            controller.send(text)
            return
        }
        chatScope.launch {
            val outgoing = withContext(Dispatchers.IO) {
                picks.map { p -> readOutgoing(p) }
            }
            // Хоть один файл не прочитался (отозван доступ, слишком большой) — не отправляем
            // ничего: текст и вложения не теряем, показываем ошибку, повтор — ещё один тап Send.
            if (outgoing.any { it == null }) {
                notify(Notice(readFailedToast, long = true))
                return@launch
            }
            controller.send(text, outgoing.filterNotNull())
            pending = emptyList()
        }
    }

    // Протягивание переписки убирает клавиатуру — так ведёт себя любой мессенджер, и без
    // этого выйти из ввода нечем: своей кнопки «Готово» у поля нет, а хост-приложение
    // обычно показывает экран без панели действий. Зеркало iOS-поведения
    // (`scrollDismissesKeyboard` в ChatView).
    //
    // Реагируем только на палец (`UserInput`, бывший `Drag`): программная прокрутка к свежему сообщению не
    // должна закрывать клавиатуру человеку, который в этот момент печатает.
    val keyboardController = LocalSoftwareKeyboardController.current
    val dismissKeyboardOnScroll = remember(keyboardController) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && available.y != 0f) {
                    keyboardController?.hide()
                }
                return Offset.Zero
            }
        }
    }

    // Handshake — на первом показе экрана, а не на старте приложения: иначе визитор
    // записывался бы каждому, кто чат ни разу не открыл.
    //
    // Наблюдатель жизненного цикла, а не `LaunchedEffect`: тот срабатывал ровно один раз
    // (ключ `controller` живёт в синглтоне SDK и не меняется), поэтому возврат приложения из
    // фона не догонял ленту, а `stop()` не звался ВООБЩЕ — догон крутился бы за закрытым
    // экраном. На iOS симметрия держится на `.onAppear`/`.onDisappear`.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(controller, lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                // ON_START приходит и на первом показе, и при возврате из фона. `start()` сам
                // решает: рукопожатие или только догон.
                Lifecycle.Event.ON_START -> controller.start()
                Lifecycle.Event.ON_STOP -> controller.stop()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            controller.stop()
        }
    }

    // Первая порция истории уже показана? До неё прыжок вниз делается БЕЗ анимации.
    //
    // История грузится асинхронно уже после открытия экрана, поэтому анимированный скролл
    // на ней читается как «чат открылся сверху и поехал вниз» — мессенджеры так себя не
    // ведут, переписка обязана открываться сразу на последнем сообщении. Анимация остаётся
    // там, где она уместна: новое сообщение в открытом чате. Зеркало iOS (`didInitialScroll`).
    // `remember`, а не `rememberSaveable`: при пересоздании экрана история перезагружается
    // с нуля, и мгновенный прыжок вниз там снова уместен.
    var didInitialScroll by remember { mutableStateOf(false) }

    // Отметка прочитанного на момент открытия экрана: от неё — первое непрочитанное и
    // разделитель «Новые сообщения». Фиксирована на время показа (см. ReadTracker.openAnchor).
    val unreadAnchor by controller.unreadAnchor.collectAsState()
    val receipts by controller.readState.collectAsState()
    val openingReceipts = remember(receipts?.conversationId) { receipts }
    val firstUnreadId = remember(state.messages, unreadAnchor, openingReceipts) {
        if (openingReceipts != null) {
            openingReceipts.firstUnreadMessageId?.let { id -> state.messages.firstOrNull { it.serverId == id }?.id }
        } else firstUnreadIndex(state.messages, unreadAnchor).takeIf { it >= 0 }?.let { state.messages[it].id }
    }

    // Плашки смены собеседника. Переход в `human`, замеченный открытым экраном, помним: менеджер
    // может вернуть диалог боту, не написав ни слова, и по ленте такую смену не восстановить.
    var observedJoin by remember(controller) { mutableStateOf<ChatTimeline.Join?>(null) }
    val timeline = remember(state.messages, state.mode, state.hasOlder, observedJoin) {
        ChatTimeline(state.messages, state.mode, state.hasOlder, observedJoin)
    }
    LaunchedEffect(state.mode) {
        if (state.mode != ChatMode.Ai) observedJoin = timeline.liveJoin
    }

    // Экран открылся на первом непрочитанном, а не внизу: новое сообщение не уводит читающего
    // вниз, пока он сам не докрутит до конца или не напишет.
    var holdUnreadPosition by remember { mutableStateOf(false) }
    LaunchedEffect(listState, holdUnreadPosition) {
        if (!holdUnreadPosition) return@LaunchedEffect
        snapshotFlow { listState.canScrollForward }
            .collect { canScroll -> if (!canScroll) holdUnreadPosition = false }
    }

    // Ключ — ПОСЛЕДНЕЕ сообщение, а не размер ленты: подгрузка старых сверху меняет размер,
    // но не должна сбрасывать читающего историю вниз.
    LaunchedEffect(state.messages.lastOrNull()?.id, state.messages.lastOrNull()?.content) {
        if (state.messages.isEmpty()) return@LaunchedEffect
        val lastIndex = state.messages.size - 1
        if (didInitialScroll) {
            if (holdUnreadPosition && state.messages.last().role != "user") return@LaunchedEffect
            holdUnreadPosition = false
            listState.animateScrollToItem(lastIndex)
        } else {
            didInitialScroll = true
            // Без анимации — экран должен ОТКРЫТЬСЯ на месте, а не доехать туда. Место — первое
            // непрочитанное входящее (если оно есть), иначе последнее сообщение. Отметка берётся
            // из контроллера, а не из композиции: `start()` ставит её прямо перед этим кадром.
            val summary = controller.readState.value
            val target = if (summary == null) initialScrollIndex(state.messages, controller.unreadAnchor.value)
            else summary.firstUnreadMessageId?.let { id ->
                state.messages.indexOfFirst { it.serverId == id }.takeIf { it >= 0 }
            } ?: lastIndex
            holdUnreadPosition = target < lastIndex
            listState.scrollToItem(target)
        }
    }

    // Плашка в конце ленты без нового сообщения (сменился режим): доезжаем до неё, только если
    // человек и так стоял внизу. «Внизу» берётся из прошлой раскладки — в композиции, до того
    // как плашка удлинила последнюю строку; чтение без подписки, чтобы прокрутка не дёргала
    // перекомпоновку экрана. Программная прокрутка клавиатуру не прячет (см. dismissKeyboardOnScroll).
    val tail = timeline.rows.lastOrNull()?.let { it.message.id to it.after }
    val wasAtBottom = remember(tail) { Snapshot.withoutReadObservation { !listState.canScrollForward } }
    LaunchedEffect(tail) {
        if (!didInitialScroll || !wasAtBottom || holdUnreadPosition || tail?.second.isNullOrEmpty()) return@LaunchedEffect
        withFrameNanos { } // раскладка с плашкой
        val info = listState.layoutInfo
        val last = info.visibleItemsInfo.lastOrNull() ?: return@LaunchedEffect
        if (last.index != info.totalItemsCount - 1) return@LaunchedEffect
        val overflow = last.offset + last.size - (info.viewportEndOffset - info.afterContentPadding)
        if (overflow > 0) listState.animateScrollBy(overflow.toFloat())
    }

    // Подгрузка старых: верх ленты (первые [OLDER_PREFETCH_ITEMS] строк) в зоне видимости.
    // Позицию при вставке сверху держит сам LazyColumn — строки с ключами, первая видимая
    // остаётся на месте. Эффект перезапускается по окончании загрузки: если лента всё ещё
    // короче экрана (верх виден), грузится следующая страница. После ошибки — только по
    // «Повторить», автоповтора нет.
    LaunchedEffect(listState, didInitialScroll, state.hasOlder, state.loadingOlder, state.olderFailed) {
        if (!didInitialScroll || !state.hasOlder || state.loadingOlder || state.olderFailed) return@LaunchedEffect
        snapshotFlow { listState.firstVisibleItemIndex }
            .collect { first -> if (first < OLDER_PREFETCH_ITEMS) controller.loadOlder() }
    }

    // Лента едет ВМЕСТЕ с клавиатурой, кадр в кадр.
    //
    // Поле ввода поднимается на высоту вставки (`imePadding` в `ChatInput`), область списка на
    // столько же укорачивается, а прокрутка сама по себе не меняется: на выезде нижние
    // сообщения уходят под поле, на уходе лента остаётся задранной.
    //
    // Прокручиваем на РАЗНИЦУ вставки, а не «до последнего элемента»: система отдаёт высоту
    // на каждом кадре анимации, и сдвиг на дельту оставляет содержимое неподвижным
    // относительно клавиатуры — то есть плавным. Прыжок «доехать до низа» одним куском (хоть
    // в начале анимации, хоть в конце) виден именно как рывок.
    //
    // Дельта, а не «прижать низ», ещё и потому, что человек может читать историю выше: его
    // место сохраняется, лента просто не уезжает под клавиатуру.
    val imeBottom = WindowInsets.ime.getBottom(LocalDensity.current)
    var previousImeBottom by remember { mutableIntStateOf(imeBottom) }
    LaunchedEffect(imeBottom) {
        val delta = imeBottom - previousImeBottom
        previousImeBottom = imeBottom
        if (delta == 0) return@LaunchedEffect

        val lastIndex = state.messages.lastIndex
        if (lastIndex >= 0 && !listState.canScrollForward) {
            // Лента стоит В САМОМ НИЗУ — держим низ, а не сдвигаем на дельту. У нижней
            // границы сдвиг упирается в конец списка: часть хода пропадает молча, и на
            // обратном ходе (клавиатура уходит) полная дельта уносит ленту ВЫШЕ последнего
            // сообщения. На выезде хватает прижать конец, на уходе низ остаётся низом сам —
            // список пересчитывает предел прокрутки под выросшую высоту.
            if (delta > 0) listState.scrollToItem(lastIndex)
            return@LaunchedEffect
        }

        listState.scrollBy(delta.toFloat())
    }

    CompositionLocalProvider(LocalNotify provides notify) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        if (showHeader) {
            ChatHeader(
                title = title ?: stringResource(Res.string.meerbot_chat_title),
                onClose = onClose,
            )
            HorizontalDivider()
        }

        Box(
            modifier = Modifier
                .weight(1f)
                // Тап по переписке убирает клавиатуру — в пару к «протянул = закрыл» выше.
                // Без него выйти из ввода нечем: своей кнопки «Готово» у поля нет, а хост
                // обычно показывает экран без панели действий. `detectTapGestures` забирает
                // только тап, прокрутка списка внутри продолжает работать.
                .pointerInput(keyboardController) {
                    detectTapGestures(onTap = { keyboardController?.hide() })
                },
        ) {
            if (state.messages.isEmpty()) {
                EmptyState(
                    text = state.greeting
                        ?: stringResource(
                            if (state.ready) Res.string.meerbot_empty_greeting
                            else Res.string.meerbot_connecting
                        ),
                )
            } else {
                if (didInitialScroll) VisibleChatReceipts(controller, listState)
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxSize()
                        .nestedScroll(dismissKeyboardOnScroll)
                        .semantics {
                            contentDescription = listDescription
                        },
                    contentPadding = PaddingValues(vertical = 8.dp),
                ) {
                    items(timeline.rows, key = { it.message.id }) { row ->
                        val message = row.message
                        // Разделитель и плашки смены собеседника — внутри строки сообщения, а не
                        // отдельными строками списка: лишняя строка сдвигала бы индексы, к которым
                        // привязаны доскролл и сдвиг под клавиатуру. Серверный маркер смены
                        // рисуется только плашкой ([ChatTimeline]), его повтор — пустой строкой.
                        Column {
                            if (message.id == firstUnreadId) NewMessagesDivider(accent = accent)
                            row.before.forEach { SpeakerNoticePill(it) }
                            if (row.showsMessage) MessageBubble(controller = controller, message = message, accent = accent)
                            row.after.forEach { SpeakerNoticePill(it) }
                            // Скрытый служебный ответ без плашки: строка нулевой высоты никогда не
                            // попала бы в видимые, и непрочитанный ответ висел бы в счётчике вечно.
                            if (!row.showsMessage && row.before.isEmpty() && row.after.isEmpty() && message.canReceiveReceipt) {
                                Spacer(Modifier.height(1.dp))
                            }
                        }
                    }
                }
                // Статус подгрузки — поверх ленты, а не строкой списка: строка сдвигала бы
                // индексы, к которым привязаны доскролл и сдвиг под клавиатуру.
                OlderHistoryStatus(
                    loading = state.loadingOlder,
                    failed = state.olderFailed,
                    onRetry = controller::loadOlder,
                    modifier = Modifier.align(Alignment.TopCenter).padding(top = 8.dp),
                )
            }
            PlatformNotice(
                notice = notice,
                onShown = { notice = null },
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp),
            )
        }

        AnimatedVisibility(
            visible = state.operatorTyping != null,
            enter = fadeIn() + expandVertically(),
            exit = fadeOut(),
        ) {
            TypingRow(name = state.operatorTyping.orEmpty())
        }

        state.connectionError?.let { error ->
            ConnectionBanner(
                text = stringResource(error.messageRes),
                onRetry = when {
                    state.retryable != null -> controller::retry
                    !state.ready -> controller::start
                    else -> null
                },
            )
        }

        QuickReplyButtons(controller)
        ChatInput(
            draft = state.draft,
            sending = state.sending,
            closed = state.mode == ChatMode.Closed,
            accent = accent,
            pending = pending,
            canAttach = pending.size < ChatController.MAX_ATTACHMENTS,
            onDraftChange = controller::setDraft,
            onPickMedia = pickers.pickMedia,
            onPickFile = pickers.pickFile,
            onRemovePending = { p -> pending = pending.filterNot { it === p } },
            onSend = { submit() },
        )
    }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChatHeader(title: String, onClose: (() -> Unit)?) {
    TopAppBar(
        title = { Text(title, fontWeight = FontWeight.SemiBold) },
        actions = {
            if (onClose != null) {
                IconButton(onClick = onClose) {
                    Icon(
                        Icons.Default.Close,
                        contentDescription = stringResource(Res.string.meerbot_close),
                    )
                }
            }
        },
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = MaterialTheme.colorScheme.surface,
            titleContentColor = MaterialTheme.colorScheme.onSurface,
        ),
    )
}

@Composable
private fun EmptyState(text: String) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.bodyLarge,
        )
    }
}

@Composable
private fun MessageBubble(controller: ChatController, message: ChatMessage, accent: Color) {
    val isUser = message.role == "user"
    val bubbleColor = if (isUser) accent else MaterialTheme.colorScheme.surfaceVariant
    val textColor =
        if (isUser) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant
    val roleDescription = stringResource(
        when {
            isUser -> Res.string.meerbot_message_from_you
            message.isBroadcast -> Res.string.meerbot_message_broadcast
            else -> Res.string.meerbot_message_from_bot
        }
    )
    val notDelivered = stringResource(Res.string.meerbot_not_delivered)
    val attachmentLabel = stringResource(Res.string.meerbot_attachment_generic)
    val hasText = message.content.isNotEmpty()
    // Пузырь читается вслух одной репликой: «Ваше сообщение: …», а не по кускам. Вложения и
    // недоставку включаем в ту же реплику — иначе о них узнают только зрячие.
    val bubbleDescription = buildString {
        append(roleDescription)
        append(": ")
        message.replyTo?.let { append(it.text.ifEmpty { attachmentLabel }).append(" · ") }
        if (hasText) append(message.content)
        message.reaction?.let { append(" ").append(it) }
        message.managerReaction?.let { append(" ").append(it) }
        message.attachments.forEach {
            if (isNotEmpty() && last() != ' ') append(" ")
            append(attachmentLabel)
            append(" ")
            append(it.fileName)
        }
        if (message.failed) {
            append(", ")
            append(notDelivered)
        }
    }
    val hasButtons = message.buttons.isNotEmpty()

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .semantics(mergeDescendants = true) {
                contentDescription = bubbleDescription
            },
        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start,
    ) {
        Column(horizontalAlignment = if (isUser) Alignment.End else Alignment.Start) {
            Column(
                modifier = Modifier
                    .widthIn(max = 300.dp)
                    // С кнопками пузырь во всю допустимую ширину: кнопки тянутся по нему.
                    .then(if (hasButtons) Modifier.fillMaxWidth() else Modifier)
                    .clip(
                        RoundedCornerShape(
                            topStart = 16.dp,
                            topEnd = 16.dp,
                            bottomStart = if (isUser) 16.dp else 4.dp,
                            bottomEnd = if (isUser) 4.dp else 16.dp,
                        )
                    )
                    .background(bubbleColor)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                message.replyTo?.let { quote ->
                    Text(
                        quote.text.ifEmpty { attachmentLabel },
                        style = MaterialTheme.typography.labelMedium,
                        color = textColor.copy(alpha = 0.8f),
                        maxLines = 2,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        modifier = Modifier.background(textColor.copy(alpha = 0.1f), RoundedCornerShape(6.dp)).padding(6.dp),
                    )
                    Spacer(Modifier.height(4.dp))
                }
                if (message.attachments.isNotEmpty()) {
                    MessageAttachments(
                        controller = controller,
                        message = message,
                        onSurface = textColor,
                        accent = accent,
                    )
                    if (hasText || message.streaming) Spacer(modifier = Modifier.height(6.dp))
                }
                if (message.streaming && message.content.isEmpty() && message.attachments.isEmpty()) {
                    // Модель ещё думает — текста нет вовсе. Раньше здесь оставался ОДИН
                    // символ `▍`, и пузырь выглядел как обрывок непонятного глифа: человек
                    // не понимал, ответ это или сбой. Три пульсирующие точки — то, чем
                    // «собеседник печатает» показывают все мессенджеры, объяснять их не надо.
                    TypingDots()
                } else if (hasText || message.streaming) {
                    // Текст уже пошёл — курсор в конце строки читается как курсор (так
                    // делают ChatGPT и Claude), но ТОЛЬКО мигающий: статичный символ в
                    // конце ответа неотличим от опечатки бота. Пустой текст при непустом
                    // вложении (сообщение только с файлом) строку не рисует вовсе.
                    val cursor = if (message.streaming && blinkVisible()) "▍" else ""
                    Text(
                        message.content + cursor,
                        color = textColor,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                if (message.reaction != null || message.managerReaction != null) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        message.reaction?.let { Text(it, color = textColor) }
                        message.managerReaction?.let { Text(it, color = textColor) }
                    }
                }
                // Время — у своих сообщений и ответов поддержки; у своих ещё и отметка доставки.
                // У пишущегося ответа времени нет: оно появится вместе с готовым текстом.
                if (isUser || (message.role == "assistant" && !message.streaming)) {
                    MessageFooter(message = message, color = textColor.copy(alpha = 0.65f))
                }
                if (hasButtons) {
                    Spacer(modifier = Modifier.height(8.dp))
                    MessageButtons(controller, message, accent)
                }
            }
            if (message.failed) {
                Text(
                    stringResource(Res.string.meerbot_not_delivered),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.padding(top = 2.dp, start = 4.dp, end = 4.dp),
                )
            }
        }
    }
}

/** Ссылки и баннеры используют один обработчик. Статистика не задерживает навигацию. */
@Composable
internal fun linkHandler(controller: ChatController): (Long?, String?, String, Boolean) -> Unit {
    val uriHandler = LocalUriHandler.current
    val notify = LocalNotify.current
    val noHandler = stringResource(Res.string.meerbot_link_no_handler)
    return { messageId, id, url, attachment ->
        if (messageId != null && id != null) controller.trackClick(messageId, id, attachment)
        try {
            if (MeerBotCore.onLinkTap?.invoke(url) != true) uriHandler.openUri(url)
        } catch (error: Exception) {
            SdkLog.warn("link_open_failed: ${error.javaClass.simpleName}")
            notify(Notice(noHandler, long = false))
        }
    }
}

/** Обёртка для своего экрана, чтобы не терять уведомления об ошибках просмотра файлов и ссылок. */
@Composable
fun ChatNotices(onNotice: (String) -> Unit, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalNotify provides { onNotice(it.text) }, content = content)
}

@Composable
fun QuickReplyButtons(controller: ChatController, modifier: Modifier = Modifier) {
    val suggestions by controller.quickReplies.collectAsState()
    val state by controller.state.collectAsState()
    var sent by remember(controller) { mutableStateOf(false) }
    LaunchedEffect(state.sending) { if (state.sending) sent = true }
    if (sent || !state.ready || state.sending || state.mode == ChatMode.Closed || suggestions.isEmpty()) return
    Row(
        modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        suggestions.forEach { question ->
            OutlinedButton(
                onClick = { controller.reply(question) },
                modifier = Modifier.heightIn(min = 48.dp),
            ) { Text(question.text.replace('\n', ' '), maxLines = 1) }
        }
    }
}

@Composable
fun MessageButtons(controller: ChatController, message: ChatMessage, accent: Color = MaterialTheme.colorScheme.primary) {
    val open = linkHandler(controller)
    val state by controller.state.collectAsState()
    val messageId = message.serverId
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        message.buttons.forEach { button ->
            if (button.type == "rating" && messageId != null) {
                Rating(controller, messageId, button)
            } else if (button.type == "link" || (button.type == "reply" && messageId != null)) {
                val enabled = button.type == "link" || (!state.sending && state.mode != ChatMode.Closed)
                TextButton(
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    enabled = enabled,
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.textButtonColors(
                        containerColor = MaterialTheme.colorScheme.surface,
                        contentColor = accent,
                    ),
                    onClick = {
                        if (button.type == "reply" && messageId != null) controller.reply(messageId, button)
                        else open(messageId, button.id, button.url, false)
                    },
                ) { Text(button.text, textAlign = TextAlign.Center, fontWeight = FontWeight.SemiBold) }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Rating(controller: ChatController, messageId: Long, button: MessageButton) {
    val title = button.text.ifBlank { stringResource(Res.string.meerbot_rate) }
    val thumbs = button.scale == "thumbs"
    fun label(score: Int) = if (thumbs) (if (score == 5) "👍" else "👎") else "$score ★"
    Text(title, style = MaterialTheme.typography.labelLarge)
    if (button.value != null) {
        Text(stringResource(Res.string.meerbot_rated, label(button.value)))
    } else {
        FlowRow {
            button.scores.forEach { score ->
                TextButton(
                    onClick = { controller.rate(messageId, button, score) },
                    modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                    contentPadding = PaddingValues(4.dp),
                ) { Text(label(score)) }
            }
        }
    }
}

/** Плашка смены собеседника: «Менеджер подключён» / «Снова на связи бот». */
@Composable
private fun SpeakerNoticePill(kind: SpeakerNotice) {
    Box(Modifier.fillMaxWidth().padding(vertical = 4.dp), contentAlignment = Alignment.Center) {
        Text(
            stringResource(
                when (kind) {
                    SpeakerNotice.Manager -> Res.string.meerbot_notice_manager
                    SpeakerNotice.Bot -> Res.string.meerbot_notice_bot
                }
            ),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.background(MaterialTheme.colorScheme.surfaceVariant, CircleShape)
                .padding(horizontal = 10.dp, vertical = 4.dp),
        )
    }
}

/**
 * Низ пузыря справа: время и у своего сообщения отметка — часы (ещё отправляется), ✓
 * (доставлено), ✓✓ (прочитано поддержкой). Для чтения вслух — один узел «время, статус»: он
 * отдельный от пузыря, чтобы статус не терялся внутри длинного текста сообщения.
 */
@Composable
private fun ColumnScope.MessageFooter(message: ChatMessage, color: Color) {
    val format = rememberTimeFormat()
    val time = remember(message.timestamp, format) { format.format(java.util.Date(message.timestamp)) }
    val mark = message.deliveryMark
    val status = mark?.let {
        stringResource(
            when (it) {
                DeliveryMark.Sending -> Res.string.meerbot_status_sending
                DeliveryMark.Delivered -> Res.string.meerbot_status_delivered
                DeliveryMark.Read -> Res.string.meerbot_status_read
            }
        )
    }
    val description = if (status == null) time else "$time, $status"
    Row(
        modifier = Modifier
            .align(Alignment.End)
            .padding(top = 2.dp)
            .semantics(mergeDescendants = true) {}
            .clearAndSetSemantics { contentDescription = description },
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(time, color = color, style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.5.sp, lineHeight = 12.sp))
        if (mark != null) MessageStatusMark(mark, color)
    }
}

/**
 * Отметка доставки, нарисованная Canvas-ом по Figma: глиф ✓ из шрифта брался бы из запасного
 * шрифта и плавал по ширине между устройствами. Галочка — ломаная в рамке 9×8 dp, ✓✓ — две
 * такие со сдвигом второй на 4 dp (рамка 13×8, внахлёст), часы — круг 9 dp и две стрелки.
 */
@Composable
internal fun MessageStatusMark(mark: DeliveryMark, color: Color, modifier: Modifier = Modifier) {
    when (mark) {
        DeliveryMark.Sending -> Canvas(modifier.size(9.dp)) {
            val stroke = 1.dp.toPx()
            val radius = size.minDimension / 2 - stroke / 2
            drawCircle(color, radius = radius, style = Stroke(width = stroke))
            drawLine(color, center, Offset(center.x, center.y - radius * 0.6f), strokeWidth = stroke, cap = StrokeCap.Round)
            drawLine(color, center, Offset(center.x + radius * 0.45f, center.y), strokeWidth = stroke, cap = StrokeCap.Round)
        }
        DeliveryMark.Delivered -> Canvas(modifier.size(9.dp, 8.dp)) { drawCheck(color, 0f) }
        DeliveryMark.Read -> Canvas(modifier.size(13.dp, 8.dp)) {
            drawCheck(color, 0f)
            drawCheck(color, 4.dp.toPx())
        }
    }
}

private fun DrawScope.drawCheck(color: Color, dx: Float) {
    val path = Path().apply {
        moveTo(dx, 4.5.dp.toPx())
        lineTo(dx + 3.dp.toPx(), 7.5.dp.toPx())
        lineTo(dx + 9.dp.toPx(), 0.5.dp.toPx())
    }
    drawPath(path, color, style = Stroke(width = 1.1.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
}

/** «Новые сообщения» над первым непрочитанным входящим. */
@Composable
private fun NewMessagesDivider(accent: Color) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        HorizontalDivider(modifier = Modifier.weight(1f), color = accent.copy(alpha = 0.4f))
        Text(
            stringResource(Res.string.meerbot_new_messages),
            modifier = Modifier.padding(horizontal = 12.dp),
            color = accent,
            style = MaterialTheme.typography.labelMedium,
        )
        HorizontalDivider(modifier = Modifier.weight(1f), color = accent.copy(alpha = 0.4f))
    }
}

@Composable
private fun TypingRow(name: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TypingDots()
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            stringResource(Res.string.meerbot_typing, name),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.labelMedium,
        )
    }
}

@Composable
private fun TypingDots() {
    val dotColor = MaterialTheme.colorScheme.onSurfaceVariant
    if (animationsDisabled()) {
        // Системная «отключить анимации» уважается: три статичные точки вместо пульсации.
        Row(verticalAlignment = Alignment.CenterVertically) {
            repeat(3) { index ->
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(dotColor),
                )
                if (index < 2) Spacer(modifier = Modifier.width(4.dp))
            }
        }
        return
    }

    val transition = rememberInfiniteTransition(label = "typing")
    Row(verticalAlignment = Alignment.CenterVertically) {
        repeat(3) { index ->
            val alpha by transition.animateFloat(
                initialValue = 0.35f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(
                    animation = tween(durationMillis = 500, delayMillis = index * 150),
                    repeatMode = RepeatMode.Reverse,
                ),
                label = "dot_$index",
            )
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(dotColor.copy(alpha = alpha)),
            )
            if (index < 2) Spacer(modifier = Modifier.width(4.dp))
        }
    }
}

@Composable
private fun ConnectionBanner(text: String, onRetry: (() -> Unit)?) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.errorContainer)
            .padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text,
            modifier = Modifier.weight(1f),
            color = MaterialTheme.colorScheme.onErrorContainer,
            style = MaterialTheme.typography.bodySmall,
        )
        if (onRetry != null) {
            TextButton(onClick = onRetry) {
                Text(
                    stringResource(Res.string.meerbot_retry),
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
            }
        }
    }
}

@Composable
private fun ChatInput(
    draft: String,
    sending: Boolean,
    closed: Boolean,
    accent: Color,
    pending: List<PendingAttachment>,
    canAttach: Boolean,
    onDraftChange: (String) -> Unit,
    onPickMedia: () -> Unit,
    onPickFile: () -> Unit,
    onRemovePending: (PendingAttachment) -> Unit,
    onSend: () -> Unit,
) {
    val canSend = (draft.isNotBlank() || pending.isNotEmpty()) && !sending && !closed
    // После отправки курсор остаётся в поле: человек пишет следующее сообщение сразу, не
    // возвращаясь к полю мышью (desktop) и не теряя клавиатуру (Android).
    val inputFocus = remember { FocusRequester() }
    val send: () -> Unit = {
        if (canSend) {
            onSend()
            runCatching { inputFocus.requestFocus() }
        }
    }

    // Вертикальную метрику поле ввода задаёт САМО, а не берёт из typography хоста. Высота
    // каретки в BasicTextField равна высоте строки, а высота строки по умолчанию — метрики
    // шрифта; у дисплейных шрифтов (Gilroy и подобные) они шире букв в полтора раза, и курсор
    // торчит над и под текстом заметной синей палкой. Явный lineHeight по кеглю прижимает
    // строку к глифам, Trim.None не даёт срезать её обратно к метрикам, Alignment.Center
    // держит текст по центру пилюли.
    //
    // Пузырям сообщений эта метрика НЕ навязывается: там строки идут одна под другой, и
    // тесный интервал только слепил бы их — они остаются на typography темы.
    val baseTextStyle = MaterialTheme.typography.bodyMedium
    val fieldTextStyle = baseTextStyle.copy(
        lineHeight = baseTextStyle.fontSize.takeOrElse { 16.sp },
        lineHeightStyle = LineHeightStyle(
            alignment = LineHeightStyle.Alignment.Center,
            trim = LineHeightStyle.Trim.None,
        ),
    )

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface)
            .navigationBarsPadding()
            .imePadding(),
    ) {
        if (pending.isNotEmpty()) {
            PendingAttachmentsStrip(pending = pending, onRemove = onRemovePending)
        }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(8.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        AttachButton(
            enabled = canAttach && !sending && !closed,
            accent = accent,
            onPickMedia = onPickMedia,
            onPickFile = onPickFile,
        )
        Spacer(modifier = Modifier.width(4.dp))
        // Пилюля и её минимальная высота живут на РОДИТЕЛЕ, а поле центрируется внутри.
        // Когда `heightIn(min = 48.dp)` стоял на самом BasicTextField, поле растягивалось до
        // 48dp, но текст оставался наверху — остаток высоты уходил целиком под строку, и она
        // висела выше центра пилюли на пару dp. Теперь лишнее делится поровну, а на длинном
        // тексте (до 5 строк) пилюля растёт от содержимого, как и раньше.
        Box(
            modifier = Modifier
                .weight(1f)
                .heightIn(min = 48.dp)
                .clip(RoundedCornerShape(20.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.CenterStart,
        ) {
            BasicTextField(
                value = draft,
                onValueChange = onDraftChange,
                enabled = !closed,
                textStyle = fieldTextStyle.copy(
                    color = MaterialTheme.colorScheme.onSurface,
                ),
                cursorBrush = androidx.compose.ui.graphics.SolidColor(accent),
                maxLines = 5,
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRequester(inputFocus)
                    .onPreviewKeyEvent { event ->
                        // Shift+Enter — отправка (desktop); без Shift Enter остаётся переносом.
                        if (sendOnShiftEnter && event.type == KeyEventType.KeyDown &&
                            event.key == Key.Enter && event.isShiftPressed
                        ) {
                            send()
                            true
                        } else {
                            false
                        }
                    }
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                decorationBox = { inner ->
                    if (draft.isEmpty()) {
                        Text(
                            stringResource(
                                if (closed) Res.string.meerbot_input_hint_closed
                                else Res.string.meerbot_input_hint
                            ),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            // Плейсхолдер идёт той же метрикой, что и сам ввод: иначе он
                            // встаёт на другую базовую линию и прыгает при первом символе.
                            style = fieldTextStyle,
                        )
                    }
                    inner()
                },
            )
        }
        Spacer(modifier = Modifier.width(8.dp))
        FilledIconButton(
            onClick = send,
            enabled = canSend,
            modifier = Modifier.size(48.dp),
            colors = IconButtonDefaults.filledIconButtonColors(
                containerColor = accent,
                contentColor = MaterialTheme.colorScheme.onPrimary,
            ),
        ) {
            Icon(Icons.AutoMirrored.Filled.Send, contentDescription = stringResource(Res.string.meerbot_send))
        }
    }
    }
}

/** Кнопка-скрепка с меню выбора источника: «Фото и видео» (Photo Picker) или «Файл». */
@Composable
private fun AttachButton(
    enabled: Boolean,
    accent: Color,
    onPickMedia: () -> Unit,
    onPickFile: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    Box {
        IconButton(
            onClick = { menuOpen = true },
            enabled = enabled,
            modifier = Modifier.size(48.dp),
        ) {
            Icon(
                imageVector = remember { attachIcon() },
                contentDescription = stringResource(Res.string.meerbot_attach),
                tint = if (enabled) accent else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
            )
        }
        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(Res.string.meerbot_attach_media)) },
                onClick = {
                    menuOpen = false
                    onPickMedia()
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(Res.string.meerbot_attach_file)) },
                onClick = {
                    menuOpen = false
                    onPickFile()
                },
            )
        }
    }
}

/** Горизонтальная лента чипов выбранных вложений над полем ввода. */
@Composable
private fun PendingAttachmentsStrip(
    pending: List<PendingAttachment>,
    onRemove: (PendingAttachment) -> Unit,
) {
    val removeLabel = stringResource(Res.string.meerbot_attach_remove)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 8.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        pending.forEach { item ->
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .padding(start = 10.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.widthIn(max = 160.dp)) {
                    Text(
                        item.fileName,
                        color = MaterialTheme.colorScheme.onSurface,
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (item.size > 0) {
                        Text(
                            humanSize(item.size),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
                IconButton(onClick = { onRemove(item) }, modifier = Modifier.size(28.dp)) {
                    Icon(
                        Icons.Default.Close,
                        contentDescription = removeLabel,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
    }
}

// ─── Чтение выбранных файлов ─────────────────────────────────────────────────────────────────

/** Потолок чтения одного файла в память (25 МБ): защита от OOM на гигантском видео. */
private const val MAX_ATTACHMENT_BYTES = 25L * 1024 * 1024

/** Прочитать байты файла для загрузки. `null` — доступ отозван, ошибка чтения или файл больше [MAX_ATTACHMENT_BYTES]. */
private fun readOutgoing(pending: PendingAttachment): OutgoingAttachment? {
    if (pending.size > MAX_ATTACHMENT_BYTES) return null
    val bytes = runCatching {
        pending.openStream()?.use { it.readBytes() }
    }.getOrNull() ?: return null
    if (bytes.size > MAX_ATTACHMENT_BYTES) return null
    return OutgoingAttachment(bytes = bytes, fileName = pending.fileName, mime = pending.mime)
}

/**
 * Фаза мигания курсора при стриминге: полсекунды виден, полсекунды нет.
 *
 * При системной «отключить анимации» курсор показывается ПОСТОЯННО, а не пропадает:
 * признак «ответ ещё пишется» нужен и там, мигание — лишь способ его подать.
 */
@Composable
private fun blinkVisible(): Boolean {
    if (animationsDisabled()) return true
    val transition = rememberInfiniteTransition(label = "meerbot-cursor")
    val phase by transition.animateFloat(
        initialValue = 0f,
        targetValue = 2f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1000, easing = LinearEasing),
        ),
        label = "meerbot-cursor-phase",
    )
    return phase < 1f
}

/** Сколько первых строк ленты считаются «верхом» — подгрузка стартует заранее, до упора. */
private const val OLDER_PREFETCH_ITEMS = 3

@Composable
private fun OlderHistoryStatus(
    loading: Boolean,
    failed: Boolean,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (!loading && !failed) return
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(16.dp),
        tonalElevation = 2.dp,
        shadowElevation = 1.dp,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (loading) {
                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(Res.string.meerbot_loading_older), style = MaterialTheme.typography.labelMedium)
            } else {
                Text(stringResource(Res.string.meerbot_older_failed), style = MaterialTheme.typography.labelMedium)
                TextButton(onClick = onRetry) { Text(stringResource(Res.string.meerbot_retry)) }
            }
        }
    }
}
