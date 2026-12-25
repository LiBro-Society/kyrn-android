package app.kyrn.services

import app.kyrn.model.ChatMessage
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import java.util.Date

class PublicTimelineRetentionTest {
    @Before fun setUp() = ChatStateHub.clear()
    @After fun tearDown() = ChatStateHub.clear()

    @Test
    fun `public history keeps newest messages while recently evicted messages stay deduplicated`() {
        val count = ChatStateHub.MAX_PUBLIC_TIMELINE_MESSAGES
        repeat(count + 10) { ChatStateHub.addPublicMessage(message(it)) }
        assertEquals((10 until count + 10).map { "fixture-$it" }, ChatStateHub.publicMessages.value.map { it.id })
        ChatStateHub.addPublicMessage(message(0))
        assertEquals(count, ChatStateHub.publicMessages.value.size)
        assertEquals("fixture-${count + 9}", ChatStateHub.publicMessages.value.last().id)
    }

    @Test
    fun `channel history and retained channel count are bounded by recent activity`() {
        val count = ChatStateHub.MAX_PUBLIC_TIMELINE_MESSAGES
        repeat(count + 10) { ChatStateHub.addChannelMessage("fixture-channel", message(it)) }
        assertEquals(count, ChatStateHub.channelMessages.value.getValue("fixture-channel").size)
        repeat(ChatStateHub.MAX_RETAINED_CHANNEL_TIMELINES - 1) {
            ChatStateHub.addChannelMessage("fixture-channel-$it", message(count + 10 + it))
        }
        ChatStateHub.addChannelMessage("fixture-channel", message(count + 100))
        ChatStateHub.addChannelMessage("fixture-new-channel", message(count + 101))
        assertEquals(ChatStateHub.MAX_RETAINED_CHANNEL_TIMELINES, ChatStateHub.channelMessages.value.size)
        assertFalse("fixture-channel-0" in ChatStateHub.channelMessages.value)
        assertEquals(count, ChatStateHub.channelMessages.value.getValue("fixture-channel").size)
    }

    @Test
    fun `retained messages cannot be duplicated after the recent ID window expires`() {
        ChatStateHub.addChannelMessage("fixture-quiet", message(0))
        ChatStateHub.addPublicMessage(message(-1))
        val updated = message(-1).copy(content = "synthetic-updated-media")
        ChatStateHub.upsertPublicMessage(updated)
        repeat(10_001) { index ->
            ChatStateHub.addChannelMessage("fixture-busy-${index / 1_000}", message(index + 1))
        }

        ChatStateHub.addChannelMessage("fixture-quiet", message(0))
        ChatStateHub.addPublicMessage(updated)

        assertEquals(listOf(message(0)), ChatStateHub.channelMessages.value["fixture-quiet"])
        assertEquals(listOf(updated), ChatStateHub.publicMessages.value)
    }

    @Test
    fun `clearing state also clears public deduplication history`() {
        ChatStateHub.addPublicMessage(message(0))
        ChatStateHub.clear()
        ChatStateHub.addPublicMessage(message(0))
        assertEquals(listOf(message(0)), ChatStateHub.publicMessages.value)
    }

    @Test
    fun `clearing unknown channels cannot bypass the retained timeline limit`() {
        repeat(100) { ChatStateHub.clearChannelMessages("fixture-absent-$it") }
        assertEquals(0, ChatStateHub.channelMessages.value.size)
    }

    private fun message(index: Int) = ChatMessage(
        id = "fixture-$index", sender = "fixture-sender", content = "synthetic-$index",
        timestamp = Date(index.toLong()), senderPeerID = "1111222233334444"
    )
}
