package app.kyrn.nostr

import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.kems.MLKEMExtractor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest
import java.util.Base64

class PqWrapTest {
    private fun signer(start: Int) = EphemeralEventSigner.fromKeyBytes(ByteArray(32) { (it + start).toByte() })
    private fun mlkem(start: Int) = PqKeys.privateKeyFromSeed64(ByteArray(64) { (it * 3 + start).toByte() })
    private fun sha256Hex(s: String) =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8)).toHexString()

    private val plaintext = "{\"kind\":13,\"content\":\"sealed\"}"

    @Test
    fun roundTrip() {
        signer(1).use { e ->
            signer(40).use { r ->
                val sk = mlkem(7)
                val content = PqWrap.encrypt(plaintext, e, r.pubkeyHex, PqKeys.parsePublicKey(sk.publicKey)!!)
                assertTrue(content.startsWith("pq1:"))
                assertEquals(plaintext, PqWrap.decrypt(content, e.pubkeyHex, r, sk))
            }
        }
    }

    @Test
    fun encryptIsRandomized() {
        signer(1).use { e ->
            signer(40).use { r ->
                val ek = PqKeys.parsePublicKey(mlkem(7).publicKey)!!
                assertNotEquals(PqWrap.encrypt(plaintext, e, r.pubkeyHex, ek), PqWrap.encrypt(plaintext, e, r.pubkeyHex, ek))
            }
        }
    }

    @Test
    fun fixedVector() {
        signer(1).use { e ->
            signer(40).use { r ->
                val sk = mlkem(7)
                val content = PqWrap.encryptWith(
                    plaintext, e, r.pubkeyHex, PqKeys.parsePublicKey(sk.publicKey)!!,
                    m = ByteArray(32) { (it + 100).toByte() },
                    nonce = ByteArray(32) { (it + 200).toByte() }
                )
                assertEquals(FIXED_VECTOR_SHA256, sha256Hex(content))
                assertEquals(plaintext, PqWrap.decrypt(content, e.pubkeyHex, r, sk))
            }
        }
    }

    @Test
    fun specStepsRecomputed() {
        signer(1).use { e ->
            signer(40).use { r ->
                val sk = mlkem(7)
                val content = PqWrap.encrypt(plaintext, e, r.pubkeyHex, PqKeys.parsePublicKey(sk.publicKey)!!)
                val data = Base64.getDecoder().decode(content.removePrefix("pq1:"))
                val kemCt = data.copyOfRange(0, 1088)
                val inner = data.copyOfRange(1088, data.size)
                val ssPq = MLKEMExtractor(sk).extractSecret(kemCt)
                val ckClassic = e.nip44ConversationKey(r.pubkeyHex)
                assertTrue(ckClassic.contentEquals(r.nip44ConversationKey(e.pubkeyHex)))
                val info = MessageDigest.getInstance("SHA-256").digest(kemCt) +
                    e.pubkeyHex.hexToByteArray() + r.pubkeyHex.hexToByteArray()
                val ck = ByteArray(32)
                HKDFBytesGenerator(SHA256Digest()).apply {
                    init(HKDFParameters(ssPq + ckClassic, "pqdm-v1".toByteArray(Charsets.UTF_8), info))
                    generateBytes(ck, 0, 32)
                }
                assertEquals(plaintext, Nip44V2.decrypt(Base64.getEncoder().encodeToString(inner), ck))
            }
        }
    }

    @Test
    fun tamperedKemCtIsDropped() {
        assertTampered { data -> data[17] = (data[17].toInt() xor 0x01).toByte() }
    }

    @Test
    fun tamperedInnerIsDropped() {
        assertTampered { data -> data[1088 + 40] = (data[1088 + 40].toInt() xor 0x80).toByte() }
    }

    @Test
    fun tamperedMacIsDropped() {
        assertTampered { data -> data[data.size - 1] = (data[data.size - 1].toInt() xor 0x01).toByte() }
    }

    private fun assertTampered(edit: (ByteArray) -> Unit) {
        signer(1).use { e ->
            signer(40).use { r ->
                val sk = mlkem(7)
                val content = PqWrap.encrypt(plaintext, e, r.pubkeyHex, PqKeys.parsePublicKey(sk.publicKey)!!)
                val data = Base64.getDecoder().decode(content.removePrefix("pq1:"))
                edit(data)
                val tampered = "pq1:" + Base64.getEncoder().encodeToString(data)
                assertNotNull(PqWrap.parse(tampered))
                assertNull(PqWrap.decrypt(tampered, e.pubkeyHex, r, sk))
            }
        }
    }

    @Test
    fun wrongPrefixIsDropped() {
        signer(1).use { e ->
            signer(40).use { r ->
                val sk = mlkem(7)
                val content = PqWrap.encrypt(plaintext, e, r.pubkeyHex, PqKeys.parsePublicKey(sk.publicKey)!!)
                val body = content.removePrefix("pq1:")
                for (bad in listOf(body, "PQ1:$body", "pq2:$body", "v2:$body", " pq1:$body")) {
                    assertNull(PqWrap.decrypt(bad, e.pubkeyHex, r, sk))
                }
            }
        }
    }

    @Test
    fun wrongRecipientIsDropped() {
        signer(1).use { e ->
            signer(40).use { r ->
                signer(80).use { other ->
                    val sk = mlkem(7)
                    val otherSk = mlkem(9)
                    val content = PqWrap.encrypt(plaintext, e, r.pubkeyHex, PqKeys.parsePublicKey(sk.publicKey)!!)
                    assertNull(PqWrap.decrypt(content, e.pubkeyHex, other, otherSk))
                    assertNull(PqWrap.decrypt(content, e.pubkeyHex, other, sk))
                    assertNull(PqWrap.decrypt(content, other.pubkeyHex, r, sk))
                }
            }
        }
    }

    @Test
    fun wrapToOtherPhoneKeyIsDropped() {
        signer(1).use { e ->
            signer(40).use { r ->
                val otherPhone = mlkem(11)
                val thisPhone = mlkem(7)
                val content = PqWrap.encrypt(plaintext, e, r.pubkeyHex, PqKeys.parsePublicKey(otherPhone.publicKey)!!)
                assertNull(PqWrap.decrypt(content, e.pubkeyHex, r, thisPhone))
                assertEquals(plaintext, PqWrap.decrypt(content, e.pubkeyHex, r, otherPhone))
            }
        }
    }

    @Test
    fun sizeBounds() {
        assertEquals(1088 + 99, PqWrap.MIN_DECODED_BYTES)
        assertEquals(1088 + 65_603, PqWrap.MAX_DECODED_BYTES)
        assertEquals(4 + 88_924, PqWrap.MAX_CONTENT_CHARS)
        signer(1).use { e ->
            signer(40).use { r ->
                val content = PqWrap.encrypt("x".repeat(65_535), e, r.pubkeyHex, PqKeys.parsePublicKey(mlkem(7).publicKey)!!)
                assertTrue(content.length <= PqWrap.MAX_CONTENT_CHARS)
                assertNotNull(PqWrap.parse(content))
            }
        }
    }

    private companion object {
        const val FIXED_VECTOR_SHA256 = "1e062ba8990498d71b6bcd7280c10513c847c298cb8a8d84ba987e8874bed6a4"
    }
}
