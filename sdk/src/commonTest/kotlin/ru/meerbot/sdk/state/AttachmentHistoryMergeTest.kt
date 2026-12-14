package ru.meerbot.sdk.state

import org.junit.Assert.assertEquals
import org.junit.Test

class AttachmentHistoryMergeTest {
    private val document = Attachment("remote-doc", "document", "text/plain", "info.txt", 12)
    private val image = Attachment("remote-image", "image", "image/jpeg", "photo.jpg", 100)
    private val remote = listOf(document, image)
    private val local = remote.map { it.copy(mediaId = Attachment.LOCAL_PREFIX + it.fileName) }

    @Test
    fun historyResolvesFilesBothBeforeAndAfterStreamAcknowledgement() {
        for (confirmed in listOf(true, false)) {
            val store = ChatStore()
            store.mergeServerMessages(listOf(ChatMessage(role = "assistant", serverId = 40, content = "Привет")))
            val sent = store.appendUserMessage("", local)
            if (confirmed) store.confirmUserMessage(sent.id, 41)
            assertEquals(40L, store.lastServerMessageId)
            val row = ChatMessage(role = "user", serverId = 41, content = "", attachments = remote)
            assertEquals(0, store.mergeServerMessages(listOf(row), mapOf(41L to sent.id)))
            assertEquals(sent.id, store.messages.last().id)
            assertEquals(remote, store.messages.last().attachments)
            store.mergeServerMessages(listOf(row.copy(attachments = emptyList())))
            assertEquals(remote, store.messages.last().attachments)
            assertEquals(41L, store.lastServerMessageId)
        }
    }

    @Test
    fun managerReplayAndLegacyEchoRecoverFiles() {
        val store = ChatStore()
        store.appendOperatorMessage("Ответ", null, serverId = 42)
        store.mergeServerMessages(listOf(ChatMessage(role = "assistant", serverId = 42, content = "Ответ", attachments = remote)))
        assertEquals(remote, store.messages.single().attachments)
        store.appendUserMessage("Следом", local)
        store.mergeServerMessages(listOf(ChatMessage(role = "user", serverId = 43, content = "Следом", attachments = remote)))
        assertEquals(2, store.messages.size)
        assertEquals(remote, store.messages.last().attachments)
    }
}
