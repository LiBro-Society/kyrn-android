package app.kyrn.nostr

import app.kyrn.kaspa.ChatPaymentProtocol
import app.kyrn.link.sync.LinkEnvelope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PqWrapSizeTest {
    private val limit = LinkEnvelope.MAX_BODY_BYTES
    private val sender = NostrIdentity.generate()
    private val recipient = NostrIdentity.generate()
    private fun mlkem(i: Int) = PqKeys.privateKeyFromSeed64(ByteArray(64) { (it * 11 + i).toByte() })
    private val sk = mlkem(1)
    private val pq = WrapKeySource { WrapKey.Pq(PqKeys.parsePublicKey(sk.publicKey)!!) }
    private val classic = WrapKeySource { WrapKey.Classic }
    private val address = "kaspa:qqqsyqcyq5rqwzqfpg9scrgwpugpzysnzs23v9ccrydpk8qarc0jqsxdsp6jf"

    private fun jsonBytes(event: NostrEvent): Int = event.toJsonString().toByteArray(Charsets.UTF_8).size

    private fun wrap(content: String, tags: List<List<String>>, source: WrapKeySource): NostrEvent =
        sender.eventSigner().use {
            Nip17Cipher.createPrivateMessageWithTags(content, recipient.publicKeyHex, it, tags, wrapKeys = source)
        }.single()

    private fun groupMax(content: String, source: (String) -> WrapKey): Int {
        val members = (0 until 14).map { NostrIdentity.generate().publicKeyHex }
        val message = sender.eventSigner().use {
            Nip17Cipher.createGroupPrivateMessage(
                content, members, it, wrapKeys = WrapKeySource { t -> source(t) },
                subject = "s".repeat(40), replyToId = "e".repeat(64)
            )
        }
        assertEquals(15, message.giftWraps.size)
        return message.giftWraps.maxOf { jsonBytes(it.second) }
    }

    @Test
    fun chatTextFits() {
        val text = "w".repeat(255)
        val size = jsonBytes(wrap(text, emptyList(), pq))
        println("pq1 chat text wrap: $size bytes")
        assertTrue(size <= limit)
    }

    @Test
    fun paymentNoticeFitsAndParsesAsToday() {
        val tags = ChatPaymentProtocol.buildExtraTags(
            txId = "ab".repeat(32), amountSompi = 500_000_000L, address = address, kaspaSigHex = "cd".repeat(64)
        )
        val notice = wrap(ChatPaymentProtocol.readableContent(500_000_000L), tags, pq)
        assertEquals(Nip17Cipher.DmCipher.PQ1, Nip17Cipher.cipherOf(notice.content))
        val opened = recipient.eventSigner().use { Nip17Cipher.decryptPrivateMessageRumor(notice, it, sk) }
        assertNotNull(opened)
        val parsed = ChatPaymentProtocol.parseRumorTags(opened!!.tags)
        assertNotNull(parsed)
        assertEquals(ChatPaymentProtocol.parseRumorTags(tags), parsed)

        val big = tags + listOf(listOf(ChatPaymentProtocol.TAG_WITNESS_RECEIPTS, "r".repeat(4_096)))
        val size = jsonBytes(wrap(ChatPaymentProtocol.readableContent(500_000_000L), big, pq))
        println("pq1 payment notice wrap with 4,096-byte receipts: $size bytes")
        assertTrue(size <= limit)
    }

    @Test
    fun circleOf15At2000CharsFits() {
        val size = groupMax("x".repeat(2_000)) { t -> if (t == sender.publicKeyHex) WrapKey.Classic else pq.keyFor(t) }
        println("pq1 circle wrap, 2,000 ASCII chars, 14 others: $size bytes")
        assertTrue(size <= limit)
    }

    @Test
    fun escapedCircleTextFitsUnder32KbLinkLimitInBothFormats() {
        val escaped6Byte = "a" + "\u0001".repeat(1_998) + "a"
        for (text in listOf(escaped6Byte, "\u20ac".repeat(2_000))) {
            val pqSize = groupMax(text) { t -> pq.keyFor(t) }
            val classicSize = groupMax(text) { WrapKey.Classic }
            println("circle wrap, 2,000 x U+${"%04X".format(text[1].code)}: pq1 $pqSize, NIP-44 $classicSize bytes")
            assertTrue(classicSize <= limit)
            assertTrue(pqSize <= limit)
        }
    }
}
