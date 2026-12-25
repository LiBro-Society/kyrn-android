package app.kyrn.nostr

import com.google.gson.Gson
import org.bouncycastle.crypto.params.MLKEMPrivateKeyParameters
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PqSendTest {
    private val gson = Gson()
    private val sender = NostrIdentity.generate()
    private val recipient = NostrIdentity.generate()

    private fun mlkem(i: Int): MLKEMPrivateKeyParameters =
        PqKeys.privateKeyFromSeed64(ByteArray(64) { (it * 7 + i).toByte() })

    private val sk = mlkem(1)
    private val ek = PqKeys.parsePublicKey(sk.publicKey)!!

    private class CountingSigner(private val inner: NostrEventSigner) : NostrEventSigner by inner {
        var signs = 0
        override fun sign(event: NostrEvent): NostrEvent = inner.sign(event).also { signs++ }
    }

    private fun open(wrap: NostrEvent, who: NostrIdentity, key: MLKEMPrivateKeyParameters?): NostrEvent? =
        who.eventSigner().use { Nip17Cipher.decryptPrivateMessageRumor(wrap, it, key) }

    private fun sealOf(wrap: NostrEvent, who: NostrIdentity, key: MLKEMPrivateKeyParameters): NostrEvent {
        val json = who.eventSigner().use { PqWrap.decrypt(wrap.content, wrap.pubkey, it, key) }
        return gson.fromJson(json!!, NostrEvent::class.java)
    }

    private fun pin(contact: String, key: ByteArray, hash: String = PqPrekeyLogic.keySha256(key)) =
        PqPin(contact, hash, key, 100L, "1".repeat(64), 1L, 1L)

    @Test
    fun pinnedRecipientGetsPq1WithNip44Seal() {
        val wrap = sender.eventSigner().use {
            Nip17Cipher.createPrivateMessage("bitchat1:pq", recipient.publicKeyHex, it, wrapKeys = { WrapKey.Pq(ek) })
        }.single()
        assertTrue(wrap.content.startsWith(PqWrap.PREFIX))
        assertEquals(Nip17Cipher.DmCipher.PQ1, Nip17Cipher.cipherOf(wrap.content))
        assertEquals(listOf(listOf("p", recipient.publicKeyHex)), wrap.tags)
        assertEquals(Nip17Cipher.DmCipher.NIP44_V2, Nip17Cipher.cipherOf(sealOf(wrap, recipient, sk).content))
        assertEquals("bitchat1:pq", open(wrap, recipient, sk)!!.content)
        assertNull(open(wrap, recipient, null))
        assertNull(open(wrap, recipient, mlkem(2)))
    }

    @Test
    fun notPinnedRecipientGetsNip44() {
        val own = sender.publicKeyHex
        val source = WrapKeySource {
            DmWrapKeys.keyFor(own, it, lookup = { _, _ -> PqPins.PinLookup.NotPinned }, relayHeld = { null })
        }
        val wrap = sender.eventSigner().use {
            Nip17Cipher.createPrivateMessage("plain text", recipient.publicKeyHex, it, wrapKeys = source)
        }.single()
        assertEquals(Nip17Cipher.DmCipher.NIP44_V2, Nip17Cipher.cipherOf(wrap.content))
        assertEquals("plain text", open(wrap, recipient, null)!!.content)
    }

    @Test
    fun unusableKeyBuildsNothing() {
        val own = sender.publicKeyHex
        val corrupt = pin(recipient.publicKeyHex, ek.encoded, hash = "0".repeat(64))
        val sources = listOf(
            WrapKeySource { DmWrapKeys.keyFor(own, it, { _, _ -> PqPins.PinLookup.Pinned(corrupt) }, { null }) },
            WrapKeySource { DmWrapKeys.keyFor(own, it, { _, _ -> PqPins.PinLookup.Error }, { null }) }
        )
        for (source in sources) {
            val signer = CountingSigner(sender.eventSigner())
            assertThrows(PqKeyUnusableException::class.java) {
                Nip17Cipher.createPrivateMessageWithTags(
                    "bitchat1:x", recipient.publicKeyHex, signer, listOf(listOf("x", "1")), wrapKeys = source
                )
            }
            assertEquals(0, signer.signs)
        }
    }

    @Test
    fun circleOf14PinnedMembersGetsPq1Each() {
        val members = (0 until 14).map { NostrIdentity.generate() }
        val keys = members.mapIndexed { i, m -> m.publicKeyHex to mlkem(10 + i) }.toMap()
        val own = sender.publicKeyHex
        val pins = keys.mapValues { (pub, k) -> pin(pub, k.publicKey) }
        val source = WrapKeySource { target ->
            DmWrapKeys.keyFor(own, target, { _, c -> pins[c]?.let { PqPins.PinLookup.Pinned(it) } ?: PqPins.PinLookup.NotPinned }, { null })
        }
        val message = sender.eventSigner().use {
            Nip17Cipher.createGroupPrivateMessage("x".repeat(2000), members.map { m -> m.publicKeyHex }, it, wrapKeys = source)
        }
        assertEquals(15, message.giftWraps.size)
        for ((target, wrap) in message.giftWraps) {
            if (target == own) {
                assertEquals(Nip17Cipher.DmCipher.NIP44_V2, Nip17Cipher.cipherOf(wrap.content))
                assertEquals(message.rumor.id, open(wrap, sender, null)!!.id)
            } else {
                assertEquals(Nip17Cipher.DmCipher.PQ1, Nip17Cipher.cipherOf(wrap.content))
                val who = members.first { it.publicKeyHex == target }
                assertEquals(message.rumor.id, open(wrap, who, keys.getValue(target))!!.id)
                assertNull(open(wrap, who, null))
            }
        }
    }

    @Test
    fun selfCopyGoesPq1ToRelayHeldKey() {
        val ownSk = mlkem(50)
        val own = sender.publicKeyHex
        val others = listOf(NostrIdentity.generate(), NostrIdentity.generate())
        val source = WrapKeySource {
            DmWrapKeys.keyFor(own, it, { _, _ -> PqPins.PinLookup.NotPinned }, { ownSk.publicKey })
        }
        val message = sender.eventSigner().use {
            Nip17Cipher.createGroupPrivateMessage("hi", others.map { o -> o.publicKeyHex }, it, wrapKeys = source)
        }
        val self = message.giftWraps.single { it.first == own }.second
        assertEquals(Nip17Cipher.DmCipher.PQ1, Nip17Cipher.cipherOf(self.content))
        assertNotNull(open(self, sender, ownSk))
        message.giftWraps.filter { it.first != own }.forEach { (_, wrap) ->
            assertEquals(Nip17Cipher.DmCipher.NIP44_V2, Nip17Cipher.cipherOf(wrap.content))
        }
    }

    @Test
    fun circleWithOneUnusableMemberBuildsNothing() {
        val members = (0 until 3).map { NostrIdentity.generate() }
        val own = sender.publicKeyHex
        val good = mlkem(20).publicKey
        val pins = mapOf(
            members[0].publicKeyHex to pin(members[0].publicKeyHex, good),
            members[1].publicKeyHex to pin(members[1].publicKeyHex, ByteArray(PqKeys.PUBLIC_KEY_BYTES) { -1 }),
            members[2].publicKeyHex to pin(members[2].publicKeyHex, good)
        )
        val source = WrapKeySource { target ->
            DmWrapKeys.keyFor(own, target, { _, c -> pins[c]?.let { PqPins.PinLookup.Pinned(it) } ?: PqPins.PinLookup.NotPinned }, { null })
        }
        val signer = CountingSigner(sender.eventSigner())
        assertThrows(PqKeyUnusableException::class.java) {
            Nip17Cipher.createGroupPrivateMessage("hi", members.map { it.publicKeyHex }, signer, wrapKeys = source)
        }
        assertEquals(0, signer.signs)
    }

    @Test
    fun selfCopyNeverDowngradesWhenOwnAccountHasPqKey() {
        val ownSk = mlkem(60)
        val own = sender.publicKeyHex

        val derived = DmWrapKeys.keyFor(
            own = own,
            recipientHex = own,
            lookup = { _, _ -> PqPins.PinLookup.NotPinned },
            relayHeld = { null },
            ownRequiresPq = { true },
            ownDerivedKey = { ownSk.publicKey }
        )
        assertTrue(derived is WrapKey.Pq)

        assertThrows(PqKeyUnusableException::class.java) {
            DmWrapKeys.keyFor(
                own = own,
                recipientHex = own,
                lookup = { _, _ -> PqPins.PinLookup.NotPinned },
                relayHeld = { null },
                ownRequiresPq = { true },
                ownDerivedKey = { null }
            )
        }

        assertThrows(PqKeyUnusableException::class.java) {
            DmWrapKeys.keyFor(
                own = own,
                recipientHex = own,
                lookup = { _, _ -> PqPins.PinLookup.NotPinned },
                relayHeld = { ByteArray(PqKeys.PUBLIC_KEY_BYTES) { -1 } }
            )
        }

        assertThrows(PqKeyUnusableException::class.java) {
            DmWrapKeys.keyForLookup(
                own = own,
                recipientHex = own,
                lookup = { _, _ -> PqPins.PinLookup.NotPinned },
                relayHeld = { PqOwnPrekeys.RelayHeldLookup.Error },
                ownRequiresPq = { false },
                ownDerivedKey = { null }
            )
        }
        assertThrows(PqKeyUnusableException::class.java) {
            DmWrapKeys.keyForLookup(
                own = own,
                recipientHex = own,
                lookup = { _, _ -> PqPins.PinLookup.NotPinned },
                relayHeld = { PqOwnPrekeys.RelayHeldLookup.Absent },
                ownRequiresPq = { null },
                ownDerivedKey = { null }
            )
        }
    }
}
