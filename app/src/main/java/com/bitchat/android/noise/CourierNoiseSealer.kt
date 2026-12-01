// Portions ported from bitchat (iOS), released under the Unlicense; distributed here under GPL-3.0.
package com.bitchat.android.noise

import com.bitchat.android.noise.southernstorm.crypto.Curve25519
import com.bitchat.android.noise.southernstorm.protocol.HandshakeState
import com.bitchat.android.noise.southernstorm.protocol.Noise
import com.bitchat.android.protocol.PrekeyBundle
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Arrays

/**
 * One-way `Noise_X_25519_ChaChaPoly_SHA256` sealing and opening for offline courier envelopes
 * and forward-secret one-time prekeys. Domain prologues match upstream bitchat byte-for-byte.
 */
object CourierNoiseSealer {
    private const val PROTOCOL_NAME = "Noise_X_25519_ChaChaPoly_SHA256"
    private const val KEY_LENGTH = 32
    /** `e` (32) + encrypted `s` (32 + 16 MAC) + payload MAC (16). */
    const val OVERHEAD_BYTES = 96

    val COURIER_PROLOGUE: ByteArray = "bitchat-courier-v1".toByteArray(Charsets.UTF_8)
    private val PREKEY_PROLOGUE_PREFIX: ByteArray = "bitchat-prekey-v1".toByteArray(Charsets.UTF_8)

    fun prekeyPrologue(prekeyID: UInt): ByteArray {
        return ByteBuffer.allocate(PREKEY_PROLOGUE_PREFIX.size + 4)
            .order(ByteOrder.BIG_ENDIAN)
            .put(PREKEY_PROLOGUE_PREFIX)
            .putInt(prekeyID.toInt())
            .array()
    }

    /** Seal [payload] to the recipient's long-term Curve25519 static public key (no forward secrecy). */
    fun sealCourierPayload(
        payload: ByteArray,
        localStaticPrivateKey: ByteArray,
        recipientStaticKey: ByteArray
    ): ByteArray = sealWithX(payload, localStaticPrivateKey, recipientStaticKey, COURIER_PROLOGUE)

    /** Open a static-sealed courier ciphertext addressed to [localStaticPrivateKey]. */
    fun openCourierPayload(
        envelopeCiphertext: ByteArray,
        localStaticPrivateKey: ByteArray
    ): OpenedCourierPayload = openWithX(envelopeCiphertext, localStaticPrivateKey, COURIER_PROLOGUE)

    /** Seal [payload] to one of the recipient's gossiped one-time prekeys (forward secret). */
    fun sealPrekeyPayload(
        payload: ByteArray,
        localStaticPrivateKey: ByteArray,
        recipientPrekey: PrekeyBundle.Prekey
    ): ByteArray = sealWithX(
        payload = payload,
        localStaticPrivateKey = localStaticPrivateKey,
        remotePublicKey = recipientPrekey.publicKey,
        prologue = prekeyPrologue(recipientPrekey.id)
    )

    /** Open an envelope sealed to our one-time prekey private key. */
    fun openPrekeyPayload(
        envelopeCiphertext: ByteArray,
        prekeyPrivateKey: ByteArray,
        prekeyID: UInt
    ): OpenedCourierPayload = openWithX(
        envelopeCiphertext = envelopeCiphertext,
        localPrivateKey = prekeyPrivateKey,
        prologue = prekeyPrologue(prekeyID)
    )

    data class OpenedCourierPayload(
        val payload: ByteArray,
        val senderStaticKey: ByteArray
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is OpenedCourierPayload) return false
            return payload.contentEquals(other.payload) && senderStaticKey.contentEquals(other.senderStaticKey)
        }

        override fun hashCode(): Int {
            var result = payload.contentHashCode()
            result = 31 * result + senderStaticKey.contentHashCode()
            return result
        }
    }

    private fun sealWithX(
        payload: ByteArray,
        localStaticPrivateKey: ByteArray,
        remotePublicKey: ByteArray,
        prologue: ByteArray
    ): ByteArray {
        require(localStaticPrivateKey.size == KEY_LENGTH) { "Local static key must be 32 bytes" }
        requireValidCurve25519PublicKey(localStaticPrivateKey, remotePublicKey)

        val handshake = HandshakeState(PROTOCOL_NAME, HandshakeState.INITIATOR)
        return try {
            handshake.setPrologue(prologue, 0, prologue.size)
            handshake.localKeyPair.setPrivateKey(localStaticPrivateKey, 0)
            handshake.remotePublicKey.setPublicKey(remotePublicKey, 0)
            handshake.start()

            val out = ByteArray(payload.size + OVERHEAD_BYTES)
            val written = handshake.writeMessage(out, 0, payload, 0, payload.size)
            out.copyOf(written)
        } finally {
            handshake.destroy()
        }
    }

    private fun openWithX(
        envelopeCiphertext: ByteArray,
        localPrivateKey: ByteArray,
        prologue: ByteArray
    ): OpenedCourierPayload {
        require(localPrivateKey.size == KEY_LENGTH) { "Local private key must be 32 bytes" }
        require(envelopeCiphertext.size >= OVERHEAD_BYTES) { "Ciphertext shorter than Noise X overhead" }

        val handshake = HandshakeState(PROTOCOL_NAME, HandshakeState.RESPONDER)
        return try {
            handshake.setPrologue(prologue, 0, prologue.size)
            handshake.localKeyPair.setPrivateKey(localPrivateKey, 0)
            handshake.start()

            val payloadBuffer = ByteArray(envelopeCiphertext.size - OVERHEAD_BYTES)
            val readLen = handshake.readMessage(
                envelopeCiphertext,
                0,
                envelopeCiphertext.size,
                payloadBuffer,
                0
            )
            val senderKey = ByteArray(KEY_LENGTH)
            handshake.remotePublicKey.getPublicKey(senderKey, 0)
            requireValidCurve25519PublicKey(localPrivateKey, senderKey)
            OpenedCourierPayload(
                payload = payloadBuffer.copyOf(readLen),
                senderStaticKey = senderKey
            )
        } finally {
            handshake.destroy()
        }
    }

    private fun requireValidCurve25519PublicKey(privateKey: ByteArray, publicKey: ByteArray) {
        require(publicKey.size == KEY_LENGTH) { "Curve25519 public key must be 32 bytes" }
        require(publicKey.any { it != 0.toByte() }) { "Null Curve25519 public key" }
        val shared = ByteArray(KEY_LENGTH)
        try {
            Curve25519.eval(shared, 0, privateKey, publicKey)
            require(shared.any { it != 0.toByte() }) { "Low-order Curve25519 public key" }
        } finally {
            Arrays.fill(shared, 0.toByte())
        }
    }
}
