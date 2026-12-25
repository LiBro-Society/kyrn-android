package app.kyrn.nostr

import com.google.gson.Gson
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class NostrEventSignerTest {
    private val gson = Gson()

    @Test
    fun signVerifies() {
        EphemeralEventSigner.generate().use { s ->
            assertTrue(HEX64.matches(s.pubkeyHex))
            val event = unsignedEvent(s.pubkeyHex)
            val result = s.sign(event)

            assertTrue(result.isValidSignature())
            assertEquals(event.computeEventIdHex(), result.id)
        }
    }

    @Test
    fun signMatchesHexPath() {
        val identity = NostrIdentity.generate()
        identity.eventSigner().use { s ->
            assertEquals(identity.publicKeyHex, s.pubkeyHex)
            val event = unsignedEvent(s.pubkeyHex)
            val result = s.sign(event)

            assertEquals(event.computeEventIdHex(), result.id)
            assertTrue(result.isValidSignature())
        }
    }

    @Test
    fun signRejectsOtherPubkey() {
        val other = NostrIdentity.generate()
        EphemeralEventSigner.generate().use { s ->
            assertThrows(IllegalArgumentException::class.java) {
                s.sign(unsignedEvent(other.publicKeyHex))
            }
        }
    }

    @Test
    fun useAfterClose() {
        val s = EphemeralEventSigner.generate()
        val pub = s.pubkeyHex
        s.close()
        s.close()

        assertEquals(pub, s.pubkeyHex)
        assertThrows(IllegalStateException::class.java) { s.sign(unsignedEvent(pub)) }
        assertThrows(IllegalStateException::class.java) { s.nip44ConversationKey(pub) }
    }

    @Test
    fun fromKeyBytesCopies() {
        val bytes = NostrKeyCrypto.generatePrivateKeyBytes()
        val expectedPub = NostrKeyCrypto.derivePublicKeyBytes(bytes.copyOf()).toHexString()

        EphemeralEventSigner.fromKeyBytes(bytes).use { s ->
            bytes.fill(0)

            assertEquals(expectedPub, s.pubkeyHex)
            val result = s.sign(unsignedEvent(s.pubkeyHex))
            assertTrue(result.isValidSignature())
            assertEquals(expectedPub, result.pubkey)
        }
    }

    @Test
    fun fromKeyBytesRejectsInvalid() {
        assertThrows(IllegalArgumentException::class.java) {
            EphemeralEventSigner.fromKeyBytes(ByteArray(32))
        }
        assertThrows(IllegalArgumentException::class.java) {
            EphemeralEventSigner.fromKeyBytes(ByteArray(31))
        }
    }

    @Test
    fun conversationKeyVector() {
        val key = EphemeralEventSigner.fromKeyBytes(SEC1.hexToByteArray()).use { s ->
            s.nip44ConversationKey(PUB2).toHexString()
        }

        assertEquals(CONVERSATION_KEY, key)
    }

    @Test
    fun conversationKeySymmetric() {
        EphemeralEventSigner.generate().use { a ->
            EphemeralEventSigner.generate().use { b ->
                assertArrayEquals(
                    a.nip44ConversationKey(b.pubkeyHex),
                    b.nip44ConversationKey(a.pubkeyHex)
                )
            }
        }
    }

    @Test
    fun conversationKeyBadPeer() {
        val badPeers = listOf("zz".repeat(32), "", "ab".repeat(31) + "a", "ff".repeat(32))
        EphemeralEventSigner.generate().use { s ->
            for (peer in badPeers) {
                assertThrows(Nip44V2.Nip44Exception::class.java) {
                    s.nip44ConversationKey(peer)
                }
            }
        }
    }

    @Test
    fun signerWrapOpensByHand() {
        val sender = NostrIdentity.generate()
        val recipient = NostrIdentity.generate()
        val wrap = sender.eventSigner().use { signer ->
            Nip17Cipher.createPrivateMessage("bitchat1:hi", recipient.publicKeyHex, signer, wrapKeys = { WrapKey.Classic }).single()
        }
        val recipientKey = recipient.privateKeyHex.hexToByteArray()

        val sealJson = Nip17TestWraps.nip44Decrypt(wrap.content, wrap.pubkey, recipientKey)
        val seal = gson.fromJson(sealJson, NostrEvent::class.java)
        assertEquals(NostrKind.SEAL, seal.kind)
        assertEquals(sender.publicKeyHex, seal.pubkey)
        assertTrue(seal.isValidSignature())

        val rumorJson = Nip17TestWraps.nip44Decrypt(seal.content, seal.pubkey, recipientKey)
        val rumor = gson.fromJson(rumorJson, NostrEvent::class.java)
        assertEquals("bitchat1:hi", rumor.content)
        assertEquals(NostrKind.DIRECT_MESSAGE, rumor.kind)

        assertTrue(wrap.isValidSignature())
        assertNotEquals(sender.publicKeyHex, wrap.pubkey)
    }

    @Test
    fun handBuiltWrapOpensViaSigner() {
        val sender = NostrIdentity.generate()
        val recipient = NostrIdentity.generate()
        val now = nowSeconds()
        val rumorBase = NostrEvent(
            pubkey = sender.publicKeyHex,
            createdAt = now,
            kind = NostrKind.DIRECT_MESSAGE,
            tags = listOf(listOf("p", recipient.publicKeyHex)),
            content = "bitchat1:hand"
        )
        val rumor = rumorBase.copy(id = rumorBase.computeEventIdHex())
        val sealContent = Nip17TestWraps.nip44Encrypt(
            gson.toJson(rumor),
            recipient.publicKeyHex,
            sender.privateKeyHex.hexToByteArray()
        )
        val seal = NostrEvent(
            pubkey = sender.publicKeyHex,
            createdAt = now,
            kind = NostrKind.SEAL,
            tags = emptyList(),
            content = sealContent
        ).sign(sender.privateKeyHex)

        val wrapKey = NostrKeyCrypto.generatePrivateKeyBytes()
        val wrapPubkey = NostrKeyCrypto.derivePublicKeyBytes(wrapKey).toHexString()
        val wrapContent = Nip17TestWraps.nip44Encrypt(
            gson.toJson(seal),
            recipient.publicKeyHex,
            wrapKey
        )
        val wrap = NostrEvent(
            pubkey = wrapPubkey,
            createdAt = now,
            kind = NostrKind.GIFT_WRAP,
            tags = listOf(listOf("p", recipient.publicKeyHex)),
            content = wrapContent
        ).sign(wrapKey.toHexString())

        val opened = recipient.eventSigner().use { signer ->
            Nip17Cipher.decryptPrivateMessage(wrap, signer)
        }

        assertNotNull(opened)
        assertEquals("bitchat1:hand", opened?.first)
        assertEquals(sender.publicKeyHex, opened?.second)
        assertEquals(now, opened?.third)
    }

    @Test
    fun decryptViaWrongSignerIsNull() {
        val sender = NostrIdentity.generate()
        val recipient = NostrIdentity.generate()
        val third = NostrIdentity.generate()
        val wrap = sender.eventSigner().use { signer ->
            Nip17Cipher.createPrivateMessage("bitchat1:x", recipient.publicKeyHex, signer, wrapKeys = { WrapKey.Classic }).single()
        }

        third.eventSigner().use { signer ->
            assertNull(Nip17Cipher.decryptPrivateMessage(wrap, signer))
        }
    }

    private fun unsignedEvent(pubkey: String): NostrEvent = NostrEvent(
        pubkey = pubkey,
        createdAt = FIXED_TIME,
        kind = 1,
        tags = emptyList(),
        content = "x"
    )

    private fun nowSeconds(): Int = (System.currentTimeMillis() / 1000).toInt()

    private companion object {
        const val FIXED_TIME = 1_700_000_000
        val HEX64 = Regex("[0-9a-f]{64}")
        const val SEC1 = "315e59ff51cb9209768cf7da80791ddcaae56ac9775eb25b6dee1234bc5d2268"
        const val PUB2 = "c2f9d9948dc8c7c38321e4b85c8558872eafa0641cd269db76848a6073e69133"
        const val CONVERSATION_KEY = "3dfef0ce2a4d80a25e7a328accf73448ef67096f65f79588e358d9a0eb9013f1"
    }
}
