// Portions ported from bitchat (iOS), released under the Unlicense; distributed here under GPL-3.0.
package com.bitchat.android.protocol

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Signed batch of one-time Curve25519 prekeys published by a peer under [MessageType.PREKEY_BUNDLE]
 * (`0x24`). Wire encoding and [signableBytes] match upstream bitchat byte-for-byte.
 */
data class PrekeyBundle(
    val noiseStaticPublicKey: ByteArray,
    val prekeys: List<Prekey>,
    val generatedAt: ULong,
    val signature: ByteArray
) {
    data class Prekey(
        val id: UInt,
        val publicKey: ByteArray
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Prekey) return false
            return id == other.id && publicKey.contentEquals(other.publicKey)
        }

        override fun hashCode(): Int {
            var result = id.hashCode()
            result = 31 * result + publicKey.contentHashCode()
            return result
        }
    }

    /** Return a copy with [newSignature] attached. */
    fun withSignature(newSignature: ByteArray): PrekeyBundle =
        copy(signature = newSignature)

    /** Canonical bytes covered by the Ed25519 bundle signature (`bitchat-prekey-bundle-v1`). */
    fun signableBytes(): ByteArray {
        val out = ByteArrayOutputStream()
        val contextBytes = SIGNING_CONTEXT.toByteArray(Charsets.UTF_8)
        out.write(contextBytes.size and 0xFF)
        out.write(contextBytes)
        appendFixedLength(noiseStaticPublicKey, KEY_LENGTH, out)
        out.write(prekeys.size and 0xFF)
        val intBuf = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN)
        for (prekey in prekeys) {
            intBuf.clear()
            intBuf.putInt(prekey.id.toInt())
            out.write(intBuf.array())
            appendFixedLength(prekey.publicKey, KEY_LENGTH, out)
        }
        val longBuf = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)
        longBuf.putLong(generatedAt.toLong())
        out.write(longBuf.array())
        return out.toByteArray()
    }

    /** Encode to canonical TLV wire bytes (`0x01..0x04`), or null if invalid. */
    fun encode(): ByteArray? {
        if (noiseStaticPublicKey.size != KEY_LENGTH || signature.size != SIGNATURE_LENGTH) return null
        if (prekeys.isEmpty() || prekeys.size > MAX_PREKEYS) return null
        val seenIds = HashSet<UInt>(prekeys.size)
        for (prekey in prekeys) {
            if (prekey.publicKey.size != KEY_LENGTH || !seenIds.add(prekey.id)) return null
        }

        val out = ByteArrayOutputStream()
        writeTlv(TAG_NOISE_STATIC_KEY, noiseStaticPublicKey, out)

        val entries = ByteArrayOutputStream(prekeys.size * ENTRY_BYTES)
        val intBuf = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN)
        for (prekey in prekeys) {
            intBuf.clear()
            intBuf.putInt(prekey.id.toInt())
            entries.write(intBuf.array())
            entries.write(prekey.publicKey)
        }
        writeTlv(TAG_PREKEYS, entries.toByteArray(), out)

        val longBuf = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)
        longBuf.putLong(generatedAt.toLong())
        writeTlv(TAG_GENERATED_AT, longBuf.array(), out)

        writeTlv(TAG_SIGNATURE, signature, out)
        return out.toByteArray()
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PrekeyBundle) return false
        return noiseStaticPublicKey.contentEquals(other.noiseStaticPublicKey) &&
            prekeys == other.prekeys &&
            generatedAt == other.generatedAt &&
            signature.contentEquals(other.signature)
    }

    override fun hashCode(): Int {
        var result = noiseStaticPublicKey.contentHashCode()
        result = 31 * result + prekeys.hashCode()
        result = 31 * result + generatedAt.hashCode()
        result = 31 * result + signature.contentHashCode()
        return result
    }

    companion object {
        const val MAX_PREKEYS = 8
        const val KEY_LENGTH = 32
        const val SIGNATURE_LENGTH = 64
        const val SIGNING_CONTEXT = "bitchat-prekey-bundle-v1"
        private const val ENTRY_BYTES = 4 + KEY_LENGTH

        private const val TAG_NOISE_STATIC_KEY = 0x01
        private const val TAG_PREKEYS = 0x02
        private const val TAG_GENERATED_AT = 0x03
        private const val TAG_SIGNATURE = 0x04

        /** Decode TLV payload into a [PrekeyBundle], skipping unknown TLVs. */
        fun decode(data: ByteArray): PrekeyBundle? {
            if (data.isEmpty()) return null
            var offset = 0
            var noiseKey: ByteArray? = null
            var prekeys: List<Prekey>? = null
            var generatedAt: ULong? = null
            var signature: ByteArray? = null

            while (offset < data.size) {
                if (offset + 3 > data.size) return null
                val type = data[offset].toInt() and 0xFF
                val length = ((data[offset + 1].toInt() and 0xFF) shl 8) or
                    (data[offset + 2].toInt() and 0xFF)
                offset += 3
                if (offset + length > data.size) return null
                val value = data.copyOfRange(offset, offset + length)
                offset += length

                when (type) {
                    TAG_NOISE_STATIC_KEY -> {
                        if (value.size != KEY_LENGTH) return null
                        noiseKey = value
                    }
                    TAG_PREKEYS -> {
                        if (value.isEmpty() || value.size % ENTRY_BYTES != 0) return null
                        val count = value.size / ENTRY_BYTES
                        if (count > MAX_PREKEYS) return null
                        val parsed = ArrayList<Prekey>(count)
                        val seenIds = HashSet<UInt>(count)
                        var entryOffset = 0
                        repeat(count) {
                            val id = ByteBuffer.wrap(value, entryOffset, 4)
                                .order(ByteOrder.BIG_ENDIAN)
                                .int
                                .toUInt()
                            if (!seenIds.add(id)) return null
                            val key = value.copyOfRange(entryOffset + 4, entryOffset + ENTRY_BYTES)
                            parsed.add(Prekey(id, key))
                            entryOffset += ENTRY_BYTES
                        }
                        prekeys = parsed
                    }
                    TAG_GENERATED_AT -> {
                        if (value.size != 8) return null
                        generatedAt = ByteBuffer.wrap(value)
                            .order(ByteOrder.BIG_ENDIAN)
                            .long
                            .toULong()
                    }
                    TAG_SIGNATURE -> {
                        if (value.size != SIGNATURE_LENGTH) return null
                        signature = value
                    }
                    else -> {
                        // Ignore unknown TLVs for forward compatibility.
                    }
                }
            }

            if (noiseKey == null || prekeys == null || generatedAt == null || signature == null) {
                return null
            }
            return PrekeyBundle(noiseKey, prekeys, generatedAt, signature)
        }

        private fun appendFixedLength(bytes: ByteArray, length: Int, out: ByteArrayOutputStream) {
            if (bytes.size >= length) {
                out.write(bytes, 0, length)
            } else {
                out.write(bytes)
                repeat(length - bytes.size) { out.write(0) }
            }
        }

        private fun writeTlv(tag: Int, value: ByteArray, out: ByteArrayOutputStream) {
            out.write(tag and 0xFF)
            out.write((value.size ushr 8) and 0xFF)
            out.write(value.size and 0xFF)
            out.write(value)
        }
    }
}
