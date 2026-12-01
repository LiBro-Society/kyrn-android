package com.bitchat.android.protocol

import com.bitchat.android.noise.CourierNoiseSealer
import com.bitchat.android.util.AppConstants
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Verifies wire compatibility against `docs/courier-test-vectors.json` from main bitchat
 * (envelope TLVs, copies clamping, daily HMAC tag derivation, canonical packet signing preimage,
 * Ed25519 verification, PrekeyBundle `0x24`, and Noise X sealing).
 */
class CourierVectorTest {

    private fun loadVectors(): JsonObject {
        val candidates = listOf(
            File("docs/courier-test-vectors.json"),
            File("../docs/courier-test-vectors.json"),
            File("../../docs/courier-test-vectors.json")
        )
        val file = candidates.firstOrNull { it.exists() }
            ?: error("docs/courier-test-vectors.json not found from ${File(".").absolutePath}")
        return JsonParser.parseString(file.readText(Charsets.UTF_8)).asJsonObject
    }

    @Test
    fun `envelope TLV matches published vector byte for byte`() {
        val v = loadVectors()
        val inputs = v.getAsJsonObject("inputs")
        val envSpec = v.getAsJsonObject("envelopeTLV")

        val ciphertext = hexToBytes(inputs.get("ciphertext").asString)
        assertArrayEquals(inputs.get("ciphertextUTF8").asString.toByteArray(Charsets.UTF_8), ciphertext)

        val envelope = CourierEnvelope(
            recipientTag = hexToBytes(inputs.get("recipientTag").asString),
            expiry = inputs.get("expiryMillis").asLong.toULong(),
            ciphertext = ciphertext,
            copies = envSpec.get("copies").asInt,
            prekeyID = envSpec.get("prekeyID").asLong.toUInt()
        )
        val encoded = envelope.encode()!!
        assertEquals(envSpec.get("encodedLength").asInt, encoded.size)
        assertEquals(envSpec.get("encoded").asString, bytesToHex(encoded))

        val decoded = CourierEnvelope.decode(encoded)!!
        assertEquals(inputs.get("expiryMillis").asLong.toULong(), decoded.expiry)
        assertEquals(envSpec.get("copies").asInt, decoded.copies)
        assertEquals(envSpec.get("prekeyID").asLong.toUInt(), decoded.prekeyID)

        // Unknown TLVs must be skipped cleanly.
        val withUnknown = encoded + hexToBytes("7f0002cafe")
        assertNotNull(CourierEnvelope.decode(withUnknown))
    }

    @Test
    fun `copies are clamped instead of rejected`() {
        val v = loadVectors()
        val inputs = v.getAsJsonObject("inputs")
        val clamping = v.getAsJsonObject("copiesClamping")
        assertEquals(clamping.get("maxCopies").asInt, CourierEnvelope.MAX_COPIES)

        val cases = clamping.getAsJsonArray("cases")
        assertTrue(cases.size() > 0)
        for (elem in cases) {
            val c = elem.asJsonObject
            val env = CourierEnvelope(
                recipientTag = hexToBytes(inputs.get("recipientTag").asString),
                expiry = inputs.get("expiryMillis").asLong.toULong(),
                ciphertext = hexToBytes(inputs.get("ciphertext").asString),
                copies = c.get("requested").asInt
            )
            assertEquals(c.get("stored").asInt, env.copies)
        }
    }

    @Test
    fun `recipient tag derivation and adjacent day window match vector`() {
        val v = loadVectors()
        val inputs = v.getAsJsonObject("inputs")
        val tagSpec = v.getAsJsonObject("recipientTagDerivation")

        val noiseKey = hexToBytes(inputs.get("noiseStaticKey").asString)
        val epochDay = tagSpec.get("epochDay").asLong.toUInt()
        assertEquals(inputs.get("epochDay").asLong.toUInt(), epochDay)

        val tag = CourierEnvelope.recipientTag(noiseKey, epochDay)
        assertEquals(tagSpec.get("expected").asString, bytesToHex(tag))
        assertEquals(CourierEnvelope.TAG_LENGTH, tag.size)

        // Verify label field explicitly.
        val msg = tagSpec.get("label").asString.toByteArray(Charsets.UTF_8) +
            byteArrayOf(
                ((epochDay.toInt() ushr 24) and 0xFF).toByte(),
                ((epochDay.toInt() ushr 16) and 0xFF).toByte(),
                ((epochDay.toInt() ushr 8) and 0xFF).toByte(),
                (epochDay.toInt() and 0xFF).toByte()
            )
        val mac = Mac.getInstance("HmacSHA256").apply {
            init(SecretKeySpec(noiseKey, "HmacSHA256"))
        }.doFinal(msg).copyOf(CourierEnvelope.TAG_LENGTH)
        assertArrayEquals(mac, tag)

        val exactMidnightMs = epochDay.toLong() * CourierEnvelope.SECONDS_PER_DAY * 1000L
        assertTrue(CourierEnvelope.candidateTags(noiseKey, exactMidnightMs).any { it.contentEquals(tag) })
        assertTrue(CourierEnvelope.candidateTags(noiseKey, exactMidnightMs + 86_399_000L).any { it.contentEquals(tag) })
    }

    @Test
    fun `packet signing preimage and ed25519 signature verify against published vector`() {
        val v = loadVectors()
        val inputs = v.getAsJsonObject("inputs")
        val envSpec = v.getAsJsonObject("envelopeTLV")
        val signingSpec = v.getAsJsonObject("packetSigning")
        val packetSpec = signingSpec.getAsJsonObject("packet")
        val sigSpec = v.getAsJsonObject("signature")

        val envelope = CourierEnvelope(
            recipientTag = hexToBytes(inputs.get("recipientTag").asString),
            expiry = inputs.get("expiryMillis").asLong.toULong(),
            ciphertext = hexToBytes(inputs.get("ciphertext").asString),
            copies = envSpec.get("copies").asInt,
            prekeyID = envSpec.get("prekeyID").asLong.toUInt()
        )
        val payload = envelope.encode()!!
        val typeInt = packetSpec.get("type").asString.removePrefix("0x").toInt(16)
        val pkt = BitchatPacket(
            version = packetSpec.get("version").asInt.toUByte(),
            type = typeInt.toUByte(),
            senderID = hexToBytes(inputs.get("senderID").asString),
            recipientID = hexToBytes(inputs.get("recipientID").asString),
            timestamp = inputs.get("timestampMillis").asLong.toULong(),
            payload = payload,
            signature = null,
            ttl = packetSpec.get("ttlOnWire").asInt.toUByte()
        )

        val unpadded = BinaryProtocol.encode(pkt, padding = false)!!
        assertEquals(signingSpec.get("unsignedUnpaddedLength").asInt, unpadded.size)
        assertEquals(signingSpec.get("unsignedUnpadded").asString, bytesToHex(unpadded))

        val preimage = pkt.toBinaryDataForSigning()!!
        assertEquals(signingSpec.get("signingPreimageLength").asInt, preimage.size)
        assertEquals(signingSpec.get("signingPreimage").asString, bytesToHex(preimage))
        assertEquals(AppConstants.SYNC_TTL_HOPS, preimage[2].toUByte())

        val seed = hexToBytes(inputs.get("signingSeed").asString)
        val priv = Ed25519PrivateKeyParameters(seed, 0)
        val pub: Ed25519PublicKeyParameters = priv.generatePublicKey()
        assertEquals(sigSpec.get("publicKey").asString, bytesToHex(pub.encoded))

        val signer = Ed25519Signer().apply {
            init(true, priv)
            update(preimage, 0, preimage.size)
        }
        val sig = signer.generateSignature()
        assertEquals(sigSpec.get("signatureLength").asInt, sig.size)

        val verifier = Ed25519Signer().apply {
            init(false, pub)
            update(preimage, 0, preimage.size)
        }
        assertTrue(verifier.verifySignature(sig))

        val signedWire = BinaryProtocol.encode(pkt.copy(signature = sig), padding = false)!!
        assertEquals(signingSpec.get("signedWireLength").asInt, signedWire.size)
    }

    @Test
    fun `prekey bundle 0x24 round-trips canonically and enforces constraints`() {
        val seed = ByteArray(32) { 0x11 }
        val edPriv = Ed25519PrivateKeyParameters(seed, 0)
        val edPub = edPriv.generatePublicKey()

        val pubA = ByteArray(32) { 0x21 }
        val pubB = ByteArray(32) { 0x22 }
        val staticKey = ByteArray(32) { 0x33 }

        val bundle = PrekeyBundle(
            noiseStaticPublicKey = staticKey,
            prekeys = listOf(PrekeyBundle.Prekey(1u, pubA), PrekeyBundle.Prekey(2u, pubB)),
            generatedAt = 1_800_000_000_000uL,
            signature = ByteArray(64)
        )
        val signer = Ed25519Signer().apply {
            init(true, edPriv)
            val data = bundle.signableBytes()
            update(data, 0, data.size)
        }
        val signedBundle = bundle.withSignature(signer.generateSignature())
        val wire = signedBundle.encode()!!

        val decoded = PrekeyBundle.decode(wire + hexToBytes("7f0002abcd"))!!
        assertEquals(signedBundle, decoded)

        val verifier = Ed25519Signer().apply {
            init(false, edPub)
            val data = decoded.signableBytes()
            update(data, 0, data.size)
        }
        assertTrue(verifier.verifySignature(decoded.signature))

        assertNull(
            signedBundle.copy(prekeys = listOf(PrekeyBundle.Prekey(7u, pubA), PrekeyBundle.Prekey(7u, pubB))).encode()
        )
        val ninePrekeys = (1..9).map { PrekeyBundle.Prekey(it.toUInt(), ByteArray(32) { idx -> (it + idx).toByte() }) }
        assertNull(signedBundle.copy(prekeys = ninePrekeys).encode())
    }

    @Test
    fun `noise X seals and opens for both static fallback and one-time prekey prologues`() {
        val (alicePriv, alicePub) = dhKeyPair()
        val (bobPriv, bobPub) = dhKeyPair()
        val (prekeyPriv, prekeyPub) = dhKeyPair()

        val plaintext = "hello offline world".toByteArray(Charsets.UTF_8)

        val staticSealed = CourierNoiseSealer.sealCourierPayload(plaintext, alicePriv, bobPub)
        val staticOpened = CourierNoiseSealer.openCourierPayload(staticSealed, bobPriv)
        assertArrayEquals(plaintext, staticOpened.payload)
        assertArrayEquals(alicePub, staticOpened.senderStaticKey)

        val prekey = PrekeyBundle.Prekey(42u, prekeyPub)
        val prekeySealed = CourierNoiseSealer.sealPrekeyPayload(plaintext, alicePriv, prekey)
        val prekeyOpened = CourierNoiseSealer.openPrekeyPayload(prekeySealed, prekeyPriv, 42u)
        assertArrayEquals(plaintext, prekeyOpened.payload)
        assertArrayEquals(alicePub, prekeyOpened.senderStaticKey)

        try {
            CourierNoiseSealer.openPrekeyPayload(prekeySealed, prekeyPriv, 43u)
            fail("Expected AEAD authentication failure with wrong prekey ID")
        } catch (_: Exception) {
        }
        try {
            CourierNoiseSealer.openCourierPayload(prekeySealed, prekeyPriv)
            fail("Expected domain separation between courier and prekey prologues")
        } catch (_: Exception) {
        }

        try {
            CourierNoiseSealer.sealCourierPayload(plaintext, alicePriv, ByteArray(32))
            fail("Expected rejection of all-zero Curve25519 key")
        } catch (_: IllegalArgumentException) {
        }
        assertFalse(staticSealed.contentEquals(prekeySealed))
    }

    private fun dhKeyPair(): Pair<ByteArray, ByteArray> {
        val dh = com.bitchat.android.noise.southernstorm.protocol.Noise.createDH("25519")
        return try {
            dh.generateKeyPair()
            ByteArray(32).also { dh.getPrivateKey(it, 0) } to
                ByteArray(32).also { dh.getPublicKey(it, 0) }
        } finally {
            dh.destroy()
        }
    }

    private fun hexToBytes(hex: String): ByteArray {
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            out[i] = hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return out
    }

    private fun bytesToHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it) }
}
