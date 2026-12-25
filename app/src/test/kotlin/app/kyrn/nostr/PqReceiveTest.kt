package app.kyrn.nostr

import com.google.gson.Gson
import org.bouncycastle.crypto.params.MLKEMPrivateKeyParameters
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.random.Random

class PqReceiveTest {
    private val gson = Gson()
    private val sender = NostrIdentity.generate()
    private val recipient = NostrIdentity.generate()
    private val sk = PqKeys.privateKeyFromSeed64(ByteArray(64) { (it * 5 + 1).toByte() })
    private val otherSk = PqKeys.privateKeyFromSeed64(ByteArray(64) { (it * 5 + 2).toByte() })
    private val ek = PqKeys.parsePublicKey(sk.publicKey)!!

    private fun rumor(text: String = "hello") =
        Nip17TestWraps.rumor(sender.publicKeyHex, recipient.publicKeyHex, text)

    private fun sealJson(rumor: NostrEvent, sealContent: String? = null): String {
        val content = sealContent ?: Nip17TestWraps.nip44Encrypt(
            gson.toJson(rumor), recipient.publicKeyHex, sender.privateKeyHex.hexToByteArray()
        )
        return gson.toJson(Nip17TestWraps.sealWithContent(sender, content))
    }

    private fun pqWrap(sealJson: String, to: String = recipient.publicKeyHex): NostrEvent {
        val (wrapPriv, _) = NostrKeyCrypto.generateKeyPair()
        val content = EphemeralEventSigner.fromKeyBytes(wrapPriv.hexToByteArray()).use { e ->
            PqWrap.encrypt(sealJson, e, to, ek)
        }
        return Nip17TestWraps.wrapWithContent(to, wrapPriv, content)
    }

    private fun open(wrap: NostrEvent, key: MLKEMPrivateKeyParameters? = sk): NostrEvent? =
        recipient.eventSigner().use { Nip17Cipher.decryptPrivateMessageRumor(wrap, it, key) }

    @Test
    fun pq1WrapOpensWithOwnKey() {
        val r = rumor("pq hello")
        val opened = open(pqWrap(sealJson(r)))
        assertNotNull(opened)
        assertEquals("pq hello", opened!!.content)
        assertEquals(sender.publicKeyHex, opened.pubkey)
        assertEquals(r.id, opened.id)
    }

    @Test
    fun pq1WrapWithoutKeyIsDropped() {
        assertNull(open(pqWrap(sealJson(rumor())), key = null))
    }

    @Test
    fun pq1WrapToAnotherKeyIsDropped() {
        assertNull(open(pqWrap(sealJson(rumor())), key = otherSk))
    }

    @Test
    fun pq1WrapForAnotherRecipientIsDropped() {
        val other = NostrIdentity.generate()
        assertNull(open(pqWrap(sealJson(rumor()), to = other.publicKeyHex)))
    }

    @Test
    fun pq1SealIsDroppedInEitherWrap() {
        val r = rumor()
        val pqSealContent = EphemeralEventSigner.fromKeyBytes(sender.privateKeyHex.hexToByteArray()).use { s ->
            PqWrap.encrypt(gson.toJson(r), s, recipient.publicKeyHex, ek)
        }
        val seal = sealJson(r, sealContent = pqSealContent)
        assertNull(open(pqWrap(seal)))
        assertNull(open(Nip17TestWraps.wrapSealJson(seal, recipient.publicKeyHex)))
    }

    @Test
    fun classicalWrapStillOpensWithKey() {
        val r = rumor("classic")
        val wrap = Nip17TestWraps.wrapRumor(r, sender, recipient.publicKeyHex)
        assertEquals("classic", open(wrap)?.content)
        assertEquals("classic", open(wrap, key = null)?.content)
    }

    @Test
    fun forgedSealSignerIsDropped() {
        val r = rumor()
        val impostor = NostrIdentity.generate()
        val content = Nip17TestWraps.nip44Encrypt(
            gson.toJson(r), recipient.publicKeyHex, impostor.privateKeyHex.hexToByteArray()
        )
        assertNull(open(pqWrap(gson.toJson(Nip17TestWraps.sealWithContent(impostor, content)))))
    }

    @Test
    fun malformedPq1WrapsAreDropped() {
        val good = pqWrap(sealJson(rumor()))
        assertNotNull(open(good))
        val rnd = Random(20261211)
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/=:-_ \u0000\u00e9"
        val content = good.content
        var cases = 0
        repeat(1500) {
            val mutated = when (rnd.nextInt(6)) {
                0 -> {
                    val i = rnd.nextInt(content.length)
                    val c = alphabet[rnd.nextInt(alphabet.length)]
                    if (content[i] == c) content.substring(0, i) + "!" + content.substring(i + 1)
                    else content.substring(0, i) + c + content.substring(i + 1)
                }
                1 -> content.substring(0, rnd.nextInt(content.length))
                2 -> content + alphabet[rnd.nextInt(alphabet.length)].toString().repeat(1 + rnd.nextInt(8))
                3 -> "pq1:" + content.substring(4 + rnd.nextInt(content.length - 4))
                4 -> content.replaceFirst("pq1:", listOf("pq2:", "PQ1:", "pq1", "pq1:pq1:", "")[rnd.nextInt(5)])
                else -> {
                    val i = 4 + rnd.nextInt(content.length - 8)
                    content.substring(0, i) + content.substring(i + 4)
                }
            }
            assertNull(open(good.copy(content = mutated)))
            cases++
        }
        val (otherWrap, otherPub) = NostrKeyCrypto.generateKeyPair()
        assertNull(open(good.copy(pubkey = otherPub)))
        assertNull(open(good.copy(pubkey = "zz")))
        assertNull(open(pqWrap("{not json")))
        assertNull(open(pqWrap(gson.toJson(rumor()))))
        assertNull(open(good.copy(content = "pq1:")))
        assertNull(open(good.copy(content = "pq1:" + "A".repeat(PqWrap.MAX_CONTENT_CHARS))))
        assertNull(open(Nip17TestWraps.wrapWithContent(recipient.publicKeyHex, otherWrap, content)))
        assertEquals(1500, cases)
    }
}
