package app.kyrn.shell

import app.kyrn.ui.screens.chat.ChatItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyChangeNoticeItemsTest {
    private val text = "Ana's message key changed"
    private val owner = "a".repeat(64)
    private val peer = "c".repeat(64)

    @Test
    fun oneNoticePerChangeWithUniqueIds() {
        val items = keyChangeNoticeItems(listOf(100L, 100L, 300L), text)
        assertEquals(listOf(100L, 100L, 300L), items.map { it.timeMs })
        val notices = items.map { it.item as ChatItem.Notice }
        assertTrue(notices.all { it.text == text })
        assertEquals(3, notices.map { it.id }.toSet().size)
    }

    @Test
    fun noChangesNoNotices() {
        assertTrue(keyChangeNoticeItems(emptyList(), text).isEmpty())
    }

    @Test
    fun noticesSitBetweenMessagesByTime() {
        val bubbles = listOf(
            ChatPaymentTimeline.TimedItem(50L, ChatItem.Bubble("m1", mine = false, text = "hi")),
            ChatPaymentTimeline.TimedItem(500L, ChatItem.Bubble("m2", mine = true, text = "yes"))
        )
        val merged = ChatPaymentTimeline.merge(
            bubbles = bubbles + keyChangeNoticeItems(listOf(200L), text),
            entries = emptyList(),
            peerPubkey = peer,
            livePaymentsByTxId = emptyMap(),
            peerFirstName = "Ana",
            ownerPubkey = owner
        )
        assertEquals(listOf("m1", "pqkey:0:200", "m2"), merged.map { it.id })
    }
}
