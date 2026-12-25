package app.kyrn.nostr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.util.Random

class RumorContentTest {
    private fun rumor(content: String, kind: Int = NostrKind.DIRECT_MESSAGE): NostrEvent =
        NostrEvent(
            pubkey = "ab".repeat(32),
            createdAt = 1_700_000_000,
            kind = kind,
            tags = listOf(listOf("p", "cd".repeat(32))),
            content = content
        )

    @Test
    fun classify_plain_text() {
        assertEquals(RumorContent.Kind.PLAIN_TEXT, RumorContent.classify(14, "hi"))
    }

    @Test
    fun classify_kind15_is_attachment() {
        assertEquals(RumorContent.Kind.ATTACHMENT, RumorContent.classify(15, "anything"))
        assertEquals(RumorContent.Kind.ATTACHMENT, RumorContent.classify(15, null))
    }

    @Test
    fun classify_empty_is_drop() {
        assertEquals(RumorContent.Kind.DROP, RumorContent.classify(14, ""))
    }

    @Test
    fun classify_blank_is_drop() {
        assertEquals(RumorContent.Kind.DROP, RumorContent.classify(14, "   \n"))
    }

    @Test
    fun classify_null_content_is_drop() {
        assertEquals(RumorContent.Kind.DROP, RumorContent.classify(14, null))
    }

    @Test
    fun classify_other_kinds_drop() {
        assertEquals(RumorContent.Kind.DROP, RumorContent.classify(1, "hi"))
        assertEquals(RumorContent.Kind.DROP, RumorContent.classify(13, "hi"))
    }

    @Test
    fun classify_max_length_text_ok() {
        assertEquals(
            RumorContent.Kind.PLAIN_TEXT,
            RumorContent.classify(14, "a".repeat(RumorContent.MAX_TEXT_CHARS))
        )
    }

    @Test
    fun classify_over_max_length_drop() {
        assertEquals(
            RumorContent.Kind.DROP,
            RumorContent.classify(14, "a".repeat(RumorContent.MAX_TEXT_CHARS + 1))
        )
    }

    @Test
    fun messageId_equals_event_id() {
        val r = rumor("hello")
        assertEquals(r.computeEventIdHex(), RumorContent.messageId(r))
    }

    @Test
    fun messageId_ignores_forged_claimed_id() {
        val r = rumor("hello")
        assertEquals(
            RumorContent.messageId(r),
            RumorContent.messageId(r.copy(id = "00".repeat(32)))
        )
    }

    @Test
    fun messageId_differs_when_content_differs() {
        assertNotEquals(
            RumorContent.messageId(rumor("first")),
            RumorContent.messageId(rumor("second"))
        )
    }

    @Test
    fun classify_fixed_seed_fuzz() {
        val random = Random(1405)
        repeat(3000) {
            val length = random.nextInt(301)
            val builder = StringBuilder()
            while (builder.length < length) {
                builder.append(random.nextInt(0x1000).toChar())
            }
            val content: String? = if (random.nextInt(10) == 0) null else builder.toString()
            val kind = random.nextInt(70_006) - 5

            val result = RumorContent.classify(kind, content)

            assertEquals(kind == NostrKind.FILE_MESSAGE, result == RumorContent.Kind.ATTACHMENT)
        }
    }
}
