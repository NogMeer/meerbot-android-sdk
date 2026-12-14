package ru.meerbot.sdk.ui

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.delay
import ru.meerbot.sdk.state.ChatController

/** Для списка с ключами ChatMessage.id. Каждое сообщение имеет свой непрерывный интервал показа. */
@Composable
fun VisibleChatReceipts(controller: ChatController, list: LazyListState) {
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    if (lifecycle != Lifecycle.State.RESUMED || !LocalWindowInfo.current.isWindowFocused) return
    val summary by controller.readState.collectAsState()
    val thread = summary?.conversationId ?: return
    val unread = summary?.unconfirmedIds.orEmpty()
    if (unread.isEmpty()) return
    val state by controller.state.collectAsState()
    val eligible = remember(state.messages, unread) {
        state.messages.mapNotNull { row ->
            val id = row.serverId ?: return@mapNotNull null
            if (row.supportsInteractions && id in unread && row.role == "assistant") row.id to id else null
        }.toMap()
    }
    val visible by remember(list, eligible) {
        derivedStateOf {
            val layout = list.layoutInfo
            layout.visibleItemsInfo.mapNotNull { item ->
                val id = eligible[item.key] ?: return@mapNotNull null
                id.takeIf { halfVisible(item.offset, item.size, layout.viewportStartOffset, layout.viewportEndOffset) }
            }.toSet()
        }
    }
    for (id in visible) key(thread, id) {
        LaunchedEffect(controller, thread, id) {
            delay(500)
            if (id in visible) controller.markVisibleRead(thread, setOf(id))
        }
    }
}

internal fun halfVisible(offset: Int, size: Int, start: Int, end: Int): Boolean =
    size > 0 && end > start && (minOf(offset + size, end) - maxOf(offset, start)) * 2 >= minOf(size, end - start)
