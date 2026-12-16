package ru.meerbot.sdk.state

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import ru.meerbot.sdk.internal.SdkLog
import ru.meerbot.sdk.internal.SdkStorage
import ru.meerbot.sdk.network.ApiClient
import ru.meerbot.sdk.network.HistoryPage

/** Серверный счётчик относится ко всему диалогу, наборы id — к загруженным страницам. */
data class ChatReceipts(
    val conversationId: Long?,
    val unreadCount: Int,
    val firstUnreadMessageId: Long?,
    val lastUnreadMessageId: Long?,
    val unreadIds: Set<Long>,
    val readIds: Set<Long>,
    val unconfirmedIds: Set<Long> = unreadIds,
)

/** Все переходы на главном потоке. Повтор после офлайна — со следующей успешной историей. */
internal class ReceiptTracker(
    private val client: ApiClient,
    private val scope: CoroutineScope,
    private val storage: SdkStorage?,
    private val tracker: ReadTracker,
    private val nextVersion: () -> Long,
) {
    private val snapshot = MutableStateFlow<ChatReceipts?>(null)
    val state = snapshot.asStateFlow()
    private var version = 0L
    private var sending: Job? = null
    private val pending = linkedSetOf<Long>()
    private val unread = mutableSetOf<Long>()
    private val unconfirmed = mutableSetOf<Long>()
    private val read = mutableSetOf<Long>()

    fun reset(clear: Boolean) {
        sending?.cancel()
        sending = null
        snapshot.value = null
        tracker.serverCount(null)
        unread.clear()
        read.clear()
        unconfirmed.clear()
        pending.clear()
        if (clear) storage?.remove(SdkStorage.KEY_RECEIPTS)
    }

    private fun save(thread: Long) {
        if (pending.isEmpty()) storage?.remove(SdkStorage.KEY_RECEIPTS)
        else storage?.putString(SdkStorage.KEY_RECEIPTS, pending.joinToString(",", prefix = "$thread:"))
    }

    fun history(page: HistoryPage, requestVersion: Long) {
        val summary = page.receipts ?: return
        val thread = summary.thread
        if (thread != client.conversationId) return
        if (snapshot.value?.conversationId != thread) {
            if (requestVersion < version) return
            reset(clear = snapshot.value?.conversationId != null)
            val saved = storage?.getString(SdkStorage.KEY_RECEIPTS)
            if (thread != null && saved?.substringBefore(':')?.toLongOrNull() == thread) {
                pending += saved.substringAfter(':').split(',').mapNotNull { it.toLongOrNull()?.takeIf { id -> id > 0 } }
            }
        }
        for (item in page.messages) {
            if (item.role != "assistant" && !item.receiptBroadcast) continue
            if (item.visitorFirstReadAt != null) {
                unconfirmed -= item.id
                read += item.id
                unread -= item.id
            } else if (item.isUnread != null && item.id !in read) {
                unconfirmed += item.id
                if (item.isUnread == true) unread += item.id
            }
        }
        if (thread != null && pending.removeAll(read)) save(thread)
        publish(summary, requestVersion)
        if (thread != null) flush(thread)
    }

    private fun publish(summary: ApiClient.ReceiptSummary, stamp: Long) {
        val previous = snapshot.value
        val current = if (stamp < version && previous != null) {
            previous.copy(unreadIds = unread.toSet(), readIds = read.toSet(), unconfirmedIds = unconfirmed.toSet())
        } else {
            version = stamp
            ChatReceipts(summary.thread, summary.count, summary.first, summary.last, unread.toSet(), read.toSet(), unconfirmed.toSet())
        }
        snapshot.value = current
        tracker.serverCount(current.unreadCount)
    }

    /** SSE не меняет счётчик сервера. Ждём видимости, как для строки из истории. */
    fun outbound(id: Long) {
        val current = snapshot.value ?: return
        if (current.conversationId == null || current.conversationId != client.conversationId ||
            id !in 1L..Int.MAX_VALUE.toLong() || id in read || !unconfirmed.add(id)) return
        snapshot.value = current.copy(unconfirmedIds = unconfirmed.toSet())
    }

    fun enqueue(thread: Long, ids: Set<Long>) {
        if (thread != snapshot.value?.conversationId || thread != client.conversationId) return
        if (pending.addAll(ids.filter { it in unconfirmed })) {
            save(thread)
            flush(thread)
        }
    }

    private fun flush(thread: Long) {
        if (pending.isEmpty() || sending?.isActive == true) return
        val revision = client.deviceRevision
        sending = scope.launch {
            try {
                while (pending.isNotEmpty()) {
                    val ids = pending.take(50)
                    val summary = client.markRead(thread, ids)
                    if (client.deviceRevision != revision || thread != client.conversationId) return@launch
                    read += ids
                    unconfirmed -= ids.toSet()
                    unread -= ids.toSet()
                    pending -= ids.toSet()
                    save(thread)
                    // Поздний ответ GET, начатого до подтверждения, не вернёт старый счётчик.
                    publish(summary, nextVersion())
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                SdkLog.warn("receipt_sync: pending=${pending.size} error=${e.javaClass.simpleName}")
            }
        }
    }
}
