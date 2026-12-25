package app.kyrn.nostr

import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Nip17SendShapeTest {
    private val gson = Gson()

    private fun sendWraps(sender: NostrIdentity, recipient: NostrIdentity, text: String): List<NostrEvent> =
        sender.eventSigner().use { s -> Nip17Cipher.createPrivateMessage(text, recipient.publicKeyHex, s, wrapKeys = { WrapKey.Classic }) }

    private fun openFor(wrap: NostrEvent, recipient: NostrIdentity): NostrEvent? =
        recipient.eventSigner().use { s -> Nip17Cipher.decryptPrivateMessageRumor(wrap, s) }

    private fun sealOf(wrap: NostrEvent, recipient: NostrIdentity): NostrEvent =
        gson.fromJson(
            Nip17TestWraps.nip44Decrypt(wrap.content, wrap.pubkey, recipient.privateKeyHex.hexToByteArray()),
            NostrEvent::class.java
        )

    @Test
    fun send_produces_exactly_one_gift_wrap() {
        val sender = NostrIdentity.generate()
        val recipient = NostrIdentity.generate()
        val wraps = sendWraps(sender, recipient, "hello other app")
        assertEquals(1, wraps.size)
    }

    @Test
    fun gift_wrap_is_kind_1059_ephemeral_tagged_and_signed() {
        val sender = NostrIdentity.generate()
        val recipient = NostrIdentity.generate()
        val wrap = sendWraps(sender, recipient, "hello other app").single()
        assertEquals(NostrKind.GIFT_WRAP, wrap.kind)
        assertFalse(wrap.pubkey == sender.publicKeyHex)
        assertTrue(wrap.tags.contains(listOf("p", recipient.publicKeyHex)))
        assertTrue(wrap.isValidSignature())
    }

    @Test
    fun gift_wrap_content_is_plain_nip44_v2() {
        val sender = NostrIdentity.generate()
        val recipient = NostrIdentity.generate()
        val wrap = sendWraps(sender, recipient, "hello other app").single()
        assertFalse(wrap.content.startsWith("v2:"))
        assertFalse(wrap.content.startsWith("pq1:"))
        assertEquals(Nip17Cipher.DmCipher.NIP44_V2, Nip17Cipher.cipherOf(wrap.content))
    }

    @Test
    fun seal_layer_is_kind_13_signed_by_sender_in_nip44() {
        val sender = NostrIdentity.generate()
        val recipient = NostrIdentity.generate()
        val wrap = sendWraps(sender, recipient, "hello other app").single()
        val seal = sealOf(wrap, recipient)
        assertEquals(NostrKind.SEAL, seal.kind)
        assertEquals(sender.publicKeyHex, seal.pubkey)
        assertFalse(seal.content.startsWith("v2:"))
        assertTrue(seal.isValidSignature())
    }

    @Test
    fun opened_rumor_is_plain_kind_14_with_only_p_tag() {
        val sender = NostrIdentity.generate()
        val recipient = NostrIdentity.generate()
        val wrap = sendWraps(sender, recipient, "hello other app").single()
        val rumor = openFor(wrap, recipient)
        assertTrue(rumor != null)
        assertEquals(NostrKind.DIRECT_MESSAGE, rumor!!.kind)
        assertEquals(sender.publicKeyHex, rumor.pubkey)
        assertEquals("hello other app", rumor.content)
        assertEquals(listOf(listOf("p", recipient.publicKeyHex)), rumor.tags)
    }

    @Test
    fun unicode_text_round_trips_exactly() {
        val sender = NostrIdentity.generate()
        val recipient = NostrIdentity.generate()
        val text = "Grüße, 世界! 🌍 ok"
        val wrap = sendWraps(sender, recipient, text).single()
        assertEquals(text, openFor(wrap, recipient)?.content)
    }

    @Test
    fun two_thousand_char_text_round_trips_exactly() {
        val sender = NostrIdentity.generate()
        val recipient = NostrIdentity.generate()
        val text = buildString { repeat(2000) { append('a' + it % 26) } }
        assertEquals(2000, text.length)
        val wrap = sendWraps(sender, recipient, text).single()
        assertEquals(text, openFor(wrap, recipient)?.content)
    }

    @Test
    fun third_party_cannot_open_send() {
        val sender = NostrIdentity.generate()
        val recipient = NostrIdentity.generate()
        val other = NostrIdentity.generate()
        val wrap = sendWraps(sender, recipient, "hello other app").single()
        assertNull(openFor(wrap, other))
    }

    @Test
    fun nip17_target_uses_inbox_relays_then_pool() {
        val inbox = listOf("wss://inbox.example.com", "wss://b.example.org")
        val pool = listOf("wss://relay.primal.net", "wss://nos.lol")
        assertEquals(
            listOf("wss://inbox.example.com", "wss://b.example.org", "wss://relay.primal.net", "wss://nos.lol"),
            Nip17InboxRelays.sendTargets(DmRecipientKind.NIP17, inbox, pool)
        )
    }

    @Test
    fun unknown_target_uses_pool_only() {
        val inbox = listOf("wss://inbox.example.com")
        val pool = listOf("wss://relay.primal.net", "wss://nos.lol")
        assertEquals(pool, Nip17InboxRelays.sendTargets(DmRecipientKind.UNKNOWN, inbox, pool))
    }

    @Test
    fun nip17_target_with_five_inbox_relays_uses_first_three() {
        val inbox = (1..5).map { "wss://r$it.example.com" }
        val pool = listOf("wss://relay.primal.net")
        assertEquals(
            listOf("wss://r1.example.com", "wss://r2.example.com", "wss://r3.example.com", "wss://relay.primal.net"),
            Nip17InboxRelays.sendTargets(DmRecipientKind.NIP17, inbox, pool)
        )
    }
}
