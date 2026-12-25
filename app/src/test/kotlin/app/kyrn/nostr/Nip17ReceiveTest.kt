package app.kyrn.nostr

import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class Nip17ReceiveTest {
    private val gson = Gson()

    private fun rumorFrom(
        sender: NostrIdentity,
        recipient: NostrIdentity,
        content: String,
        kind: Int = NostrKind.DIRECT_MESSAGE
    ): NostrEvent = Nip17TestWraps.rumor(sender.publicKeyHex, recipient.publicKeyHex, content, kind = kind)

    private fun openFor(wrap: NostrEvent, recipient: NostrIdentity): NostrEvent? =
        recipient.eventSigner().use { s -> Nip17Cipher.decryptPrivateMessageRumor(wrap, s) }

    @Test
    fun other_app_plain_text_opens() {
        val sender = NostrIdentity.generate()
        val recipient = NostrIdentity.generate()
        val rumor = rumorFrom(sender, recipient, "hello from another app")
        val wrap = Nip17TestWraps.wrapRumor(rumor, sender, recipient.publicKeyHex)

        val opened = openFor(wrap, recipient)

        assertEquals("hello from another app", opened?.content)
        assertEquals(sender.publicKeyHex, opened?.pubkey)
        assertEquals(NostrKind.DIRECT_MESSAGE, opened?.kind)
    }

    @Test
    fun legacy_wrap_rejected() {
        val sender = NostrIdentity.generate()
        val recipient = NostrIdentity.generate()
        val rumor = rumorFrom(sender, recipient, "legacy-body")
        val wrap = Nip17TestWraps.wrapRumor(
            rumor, sender, recipient.publicKeyHex,
            Nip17TestWraps.Cipher.LEGACY_V2, Nip17TestWraps.Cipher.LEGACY_V2
        )

        assertNull(openFor(wrap, recipient))
    }

    @Test
    fun mixed_layers_legacy_wrap_nip44_seal_rejected() {
        val sender = NostrIdentity.generate()
        val recipient = NostrIdentity.generate()
        val rumor = rumorFrom(sender, recipient, "mixed one")
        val wrap = Nip17TestWraps.wrapRumor(
            rumor, sender, recipient.publicKeyHex,
            sealCipher = Nip17TestWraps.Cipher.NIP44_V2,
            wrapCipher = Nip17TestWraps.Cipher.LEGACY_V2
        )

        assertNull(openFor(wrap, recipient))
    }

    @Test
    fun mixed_layers_nip44_wrap_legacy_seal_rejected() {
        val sender = NostrIdentity.generate()
        val recipient = NostrIdentity.generate()
        val rumor = rumorFrom(sender, recipient, "mixed two")
        val wrap = Nip17TestWraps.wrapRumor(
            rumor, sender, recipient.publicKeyHex,
            sealCipher = Nip17TestWraps.Cipher.LEGACY_V2,
            wrapCipher = Nip17TestWraps.Cipher.NIP44_V2
        )

        assertNull(openFor(wrap, recipient))
    }

    @Test
    fun kind15_file_rumor_keeps_kind() {
        val sender = NostrIdentity.generate()
        val recipient = NostrIdentity.generate()
        val rumor = rumorFrom(sender, recipient, "file-ref", kind = NostrKind.FILE_MESSAGE)
        val wrap = Nip17TestWraps.wrapRumor(rumor, sender, recipient.publicKeyHex)

        val opened = openFor(wrap, recipient)

        assertEquals(NostrKind.FILE_MESSAGE, opened?.kind)
    }

    @Test
    fun kind1_and_kind13_rumors_rejected() {
        val sender = NostrIdentity.generate()
        val recipient = NostrIdentity.generate()
        val kind1 = Nip17TestWraps.wrapRumor(
            rumorFrom(sender, recipient, "note", kind = 1), sender, recipient.publicKeyHex
        )
        val kind13 = Nip17TestWraps.wrapRumor(
            rumorFrom(sender, recipient, "seal", kind = NostrKind.SEAL), sender, recipient.publicKeyHex
        )

        assertNull(openFor(kind1, recipient))
        assertNull(openFor(kind13, recipient))
    }

    @Test
    fun seal_signed_by_attacker_rejected() {
        val claimedSender = NostrIdentity.generate()
        val attacker = NostrIdentity.generate()
        val recipient = NostrIdentity.generate()
        val rumor = Nip17TestWraps.rumor(
            claimedSender.publicKeyHex, recipient.publicKeyHex, "bitchat1:forged"
        )
        val wrap = Nip17TestWraps.wrapRumor(rumor, attacker, recipient.publicKeyHex)

        assertNull(openFor(wrap, recipient))
    }

    @Test
    fun seal_with_wrong_kind_rejected() {
        val sender = NostrIdentity.generate()
        val recipient = NostrIdentity.generate()
        val rumorJson = gson.toJson(rumorFrom(sender, recipient, "bitchat1:x"))
        val sealContent = Nip17TestWraps.nip44Encrypt(
            rumorJson, recipient.publicKeyHex, sender.privateKeyHex.hexToByteArray()
        )
        val seal = NostrEvent(
            pubkey = sender.publicKeyHex,
            createdAt = NostrKeyCrypto.randomizeTimestampUpToPast(),
            kind = 1,
            tags = emptyList(),
            content = sealContent
        ).sign(sender.privateKeyHex)
        val wrap = Nip17TestWraps.wrapSealJson(gson.toJson(seal), recipient.publicKeyHex)

        assertNull(openFor(wrap, recipient))
    }

    @Test
    fun seal_with_broken_signature_rejected() {
        val sender = NostrIdentity.generate()
        val recipient = NostrIdentity.generate()
        val rumorJson = gson.toJson(rumorFrom(sender, recipient, "bitchat1:tampered"))
        val validSeal = Nip17TestWraps.sealWithContent(
            sender,
            Nip17TestWraps.nip44Encrypt(rumorJson, recipient.publicKeyHex, sender.privateKeyHex.hexToByteArray())
        )
        val tamperedSeal = validSeal.copy(
            content = Nip17TestWraps.nip44Encrypt(rumorJson, recipient.publicKeyHex, sender.privateKeyHex.hexToByteArray())
        )
        val wrap = Nip17TestWraps.wrapSealJson(gson.toJson(tamperedSeal), recipient.publicKeyHex)

        assertNull(openFor(wrap, recipient))
    }

    @Test
    fun pq1_wrap_dropped() {
        val recipient = NostrIdentity.generate()
        val (wrapPriv, _) = NostrKeyCrypto.generateKeyPair()
        val wrap = Nip17TestWraps.wrapWithContent(
            recipient.publicKeyHex, wrapPriv, "pq1:AAAAAAAAAAAAAAAAAAAAAA=="
        )

        assertNull(openFor(wrap, recipient))
    }

    @Test
    fun pq1_seal_dropped() {
        val sender = NostrIdentity.generate()
        val recipient = NostrIdentity.generate()
        val seal = Nip17TestWraps.sealWithContent(sender, "pq1:AAAA")
        val wrap = Nip17TestWraps.wrapSealJson(gson.toJson(seal), recipient.publicKeyHex)

        assertNull(openFor(wrap, recipient))
    }

    @Test
    fun own_send_is_nip44_v2_both_layers() {
        val sender = NostrIdentity.generate()
        val recipient = NostrIdentity.generate()
        val wrap = sender.eventSigner().use { s ->
            Nip17Cipher.createPrivateMessage("bitchat1:x", recipient.publicKeyHex, s, wrapKeys = { WrapKey.Classic })
        }.single()
        val recipientKey = recipient.privateKeyHex.hexToByteArray()

        assertFalse(wrap.content.startsWith("v2:"))
        assertEquals(Nip17Cipher.DmCipher.NIP44_V2, Nip17Cipher.cipherOf(wrap.content))

        val seal = gson.fromJson(
            Nip17TestWraps.nip44Decrypt(wrap.content, wrap.pubkey, recipientKey),
            NostrEvent::class.java
        )
        assertEquals(NostrKind.SEAL, seal.kind)

        val inner = gson.fromJson(
            Nip17TestWraps.nip44Decrypt(seal.content, seal.pubkey, recipientKey),
            NostrEvent::class.java
        )
        assertEquals("bitchat1:x", inner.content)
        assertEquals("bitchat1:x", openFor(wrap, recipient)?.content)
    }

    @Test
    fun group_send_is_nip44_v2_and_opens() {
        val sender = NostrIdentity.generate()
        val others = List(3) { NostrIdentity.generate() }
        val message = sender.eventSigner().use { s ->
            Nip17Cipher.createGroupPrivateMessage("hi all", others.map { it.publicKeyHex }, s, wrapKeys = { WrapKey.Classic })
        }
        val identitiesByPub = (others + sender).associateBy { it.publicKeyHex }

        assertEquals(4, message.giftWraps.size)
        for ((targetPub, wrap) in message.giftWraps) {
            assertEquals(Nip17Cipher.DmCipher.NIP44_V2, Nip17Cipher.cipherOf(wrap.content))
            val opened = openFor(wrap, identitiesByPub.getValue(targetPub))
            assertEquals("hi all", opened?.content)
        }
    }

    @Test
    fun wrong_recipient_cannot_open() {
        val sender = NostrIdentity.generate()
        val recipientA = NostrIdentity.generate()
        val recipientB = NostrIdentity.generate()
        val wrap = Nip17TestWraps.wrapRumor(
            rumorFrom(sender, recipientA, "for A only"), sender, recipientA.publicKeyHex
        )

        assertNull(openFor(wrap, recipientB))
    }

    @Test
    fun dedupe_same_rumor_across_wraps() {
        val sender = NostrIdentity.generate()
        val recipient = NostrIdentity.generate()
        val rumor = rumorFrom(sender, recipient, "dedupe-payload")
        val wrap1 = Nip17TestWraps.wrapRumor(rumor, sender, recipient.publicKeyHex)
        val wrap2 = Nip17TestWraps.wrapRumor(rumor, sender, recipient.publicKeyHex)

        val r1 = openFor(wrap1, recipient)
        val r2 = openFor(wrap2, recipient)

        assertNotNull(r1)
        assertNotNull(r2)
        assertEquals(RumorContent.messageId(r1!!), RumorContent.messageId(r2!!))
        assertNotEquals(wrap1.id, wrap2.id)
    }

    @Test
    fun cipher_of_prefix_table() {
        assertEquals(Nip17Cipher.DmCipher.PQ1, Nip17Cipher.cipherOf("pq1:abc"))
        assertEquals(Nip17Cipher.DmCipher.NIP44_V2, Nip17Cipher.cipherOf("AgAAA"))
        assertEquals(Nip17Cipher.DmCipher.NIP44_V2, Nip17Cipher.cipherOf(""))
        assertEquals(Nip17Cipher.DmCipher.NIP44_V2, Nip17Cipher.cipherOf("v2:abc"))
        assertEquals(Nip17Cipher.DmCipher.NIP44_V2, Nip17Cipher.cipherOf("PQ1:abc"))
    }
}
