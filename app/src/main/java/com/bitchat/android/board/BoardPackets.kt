package com.bitchat.android.board

import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * Board wire format, byte for byte the one main bitchat uses for `MessageType.boardPost` (`0x23`).
 * See `docs/BOARD_V1.md`. Pure Kotlin: no Android types.
 *
 * Decoding is fail closed: anything that is not exactly a well-formed post or tombstone returns
 * `null`. Signatures are checked separately with [Post.verifySignature] / [Tombstone.verifySignature].
 */
object BoardWire {
    const val POST_ID_LENGTH = 16
    const val SIGNING_KEY_LENGTH = 32
    const val SIGNATURE_LENGTH = 64
    const val CONTENT_MAX_BYTES = 512
    const val NICKNAME_MAX_BYTES = 64
    const val GEOHASH_MAX_LENGTH = 12
    const val MAX_LIFETIME_MS: Long = 7L * 24L * 60L * 60L * 1000L
    const val POST_SIGNING_CONTEXT = "bitchat-board-v1"
    const val TOMBSTONE_SIGNING_CONTEXT = "bitchat-board-del-v1"
    const val FLAG_URGENT: Int = 0x01

    private const val GEOHASH_ALPHABET = "0123456789bcdefghjkmnpqrstuvwxyz"

    private const val T_KIND = 0x01
    private const val T_POST_ID = 0x02
    private const val T_GEOHASH = 0x03
    private const val T_CONTENT = 0x04
    private const val T_KEY = 0x05
    private const val T_NICKNAME = 0x06
    private const val T_CREATED = 0x07
    private const val T_EXPIRES = 0x08
    private const val T_FLAGS = 0x09
    private const val T_SIGNATURE = 0x0A
    private const val T_DELETED = 0x0B

    private const val KIND_POST = 0x01
    private const val KIND_TOMBSTONE = 0x02

    sealed class Payload {
        abstract val postId: ByteArray
        abstract val authorSigningKey: ByteArray
        abstract fun encode(): ByteArray
        abstract fun verifySignature(): Boolean
    }

    class Post(
        override val postId: ByteArray,
        val geohash: String,
        val content: String,
        override val authorSigningKey: ByteArray,
        val authorNickname: String,
        val createdAtMs: Long,
        val expiresAtMs: Long,
        val flags: Int,
        val signature: ByteArray
    ) : Payload() {
        val isUrgent: Boolean get() = flags and FLAG_URGENT != 0

        override fun encode(): ByteArray {
            val out = ByteArrayOutputStream()
            putTlv(out, T_KIND, byteArrayOf(KIND_POST.toByte()))
            putTlv(out, T_POST_ID, postId)
            putTlv(out, T_GEOHASH, geohash.toByteArray(Charsets.UTF_8))
            putTlv(out, T_CONTENT, content.toByteArray(Charsets.UTF_8))
            putTlv(out, T_KEY, authorSigningKey)
            putTlv(out, T_NICKNAME, authorNickname.toByteArray(Charsets.UTF_8))
            putTlv(out, T_CREATED, u64(createdAtMs))
            putTlv(out, T_EXPIRES, u64(expiresAtMs))
            putTlv(out, T_FLAGS, byteArrayOf(flags.toByte()))
            putTlv(out, T_SIGNATURE, signature)
            return out.toByteArray()
        }

        override fun verifySignature(): Boolean = verifyEd25519(
            signature,
            postSigningBytes(postId, geohash, content, authorSigningKey, authorNickname, createdAtMs, expiresAtMs, flags),
            authorSigningKey
        )

        override fun equals(other: Any?): Boolean =
            other is Post && encode().contentEquals(other.encode())

        override fun hashCode(): Int = encode().contentHashCode()
    }

    class Tombstone(
        override val postId: ByteArray,
        override val authorSigningKey: ByteArray,
        val deletedAtMs: Long,
        val signature: ByteArray
    ) : Payload() {
        override fun encode(): ByteArray {
            val out = ByteArrayOutputStream()
            putTlv(out, T_KIND, byteArrayOf(KIND_TOMBSTONE.toByte()))
            putTlv(out, T_POST_ID, postId)
            putTlv(out, T_KEY, authorSigningKey)
            putTlv(out, T_DELETED, u64(deletedAtMs))
            putTlv(out, T_SIGNATURE, signature)
            return out.toByteArray()
        }

        override fun verifySignature(): Boolean = verifyEd25519(
            signature,
            tombstoneSigningBytes(postId, deletedAtMs),
            authorSigningKey
        )

        override fun equals(other: Any?): Boolean =
            other is Tombstone && encode().contentEquals(other.encode())

        override fun hashCode(): Int = encode().contentHashCode()
    }

    /** Canonical bytes covered by the post signature (see `docs/BOARD_V1.md`). */
    fun postSigningBytes(
        postId: ByteArray,
        geohash: String,
        content: String,
        authorSigningKey: ByteArray,
        authorNickname: String,
        createdAtMs: Long,
        expiresAtMs: Long,
        flags: Int
    ): ByteArray {
        val out = ByteArrayOutputStream()
        appendContext(out, POST_SIGNING_CONTEXT)
        out.write(postId)
        appendLengthPrefixed(out, geohash.toByteArray(Charsets.UTF_8))
        appendLengthPrefixed(out, content.toByteArray(Charsets.UTF_8))
        out.write(authorSigningKey)
        appendLengthPrefixed(out, authorNickname.toByteArray(Charsets.UTF_8))
        out.write(u64(createdAtMs))
        out.write(u64(expiresAtMs))
        out.write(flags and 0xFF)
        return out.toByteArray()
    }

    fun tombstoneSigningBytes(postId: ByteArray, deletedAtMs: Long): ByteArray {
        val out = ByteArrayOutputStream()
        appendContext(out, TOMBSTONE_SIGNING_CONTEXT)
        out.write(postId)
        out.write(u64(deletedAtMs))
        return out.toByteArray()
    }

    /** Structural decode only; the caller must still call [Payload.verifySignature]. */
    fun decode(data: ByteArray): Payload? {
        var off = 0
        var kind: Int? = null
        var postId: ByteArray? = null
        var geohash: String? = null
        var content: String? = null
        var contentBytes = 0
        var key: ByteArray? = null
        var nickname: String? = null
        var created: Long? = null
        var expires: Long? = null
        var flags: Int? = null
        var signature: ByteArray? = null
        var deleted: Long? = null
        val seen = HashSet<Int>()

        while (off + 3 <= data.size) {
            val t = data[off].toInt() and 0xFF
            val len = ((data[off + 1].toInt() and 0xFF) shl 8) or (data[off + 2].toInt() and 0xFF)
            off += 3
            if (off + len > data.size) return null
            val v = data.copyOfRange(off, off + len)
            off += len
            val known = t in T_KIND..T_DELETED
            if (!known) continue // unknown TLVs are skipped for forward compatibility
            if (!seen.add(t)) return null // a known field twice is ambiguous: reject
            when (t) {
                T_KIND -> {
                    if (v.size != 1) return null
                    kind = v[0].toInt() and 0xFF
                }
                T_POST_ID -> {
                    if (v.size != POST_ID_LENGTH) return null
                    postId = v
                }
                T_GEOHASH -> {
                    if (v.size > GEOHASH_MAX_LENGTH) return null
                    geohash = strictUtf8(v) ?: return null
                }
                T_CONTENT -> {
                    if (v.size > CONTENT_MAX_BYTES) return null
                    contentBytes = v.size
                    content = strictUtf8(v) ?: return null
                }
                T_KEY -> {
                    if (v.size != SIGNING_KEY_LENGTH) return null
                    key = v
                }
                T_NICKNAME -> {
                    if (v.size > NICKNAME_MAX_BYTES) return null
                    nickname = strictUtf8(v) ?: return null
                }
                T_CREATED -> created = u64ToLong(v) ?: return null
                T_EXPIRES -> expires = u64ToLong(v) ?: return null
                T_FLAGS -> {
                    if (v.size != 1) return null
                    flags = v[0].toInt() and 0xFF
                }
                T_SIGNATURE -> {
                    if (v.size != SIGNATURE_LENGTH) return null
                    signature = v
                }
                T_DELETED -> deleted = u64ToLong(v) ?: return null
            }
        }
        if (off != data.size) return null // trailing bytes that are not a whole TLV

        val id = postId ?: return null
        val author = key ?: return null
        val sig = signature ?: return null

        return when (kind) {
            KIND_POST -> {
                val gh = geohash ?: return null
                val text = content ?: return null
                val nick = nickname ?: return null
                val c = created ?: return null
                val e = expires ?: return null
                val f = flags ?: return null
                if (contentBytes < 1) return null
                if (!isValidGeohash(gh)) return null
                if (e <= c || e - c > MAX_LIFETIME_MS) return null
                Post(id, gh, text, author, nick, c, e, f, sig)
            }
            KIND_TOMBSTONE -> {
                val d = deleted ?: return null
                Tombstone(id, author, d, sig)
            }
            else -> null
        }
    }

    fun isValidGeohash(geohash: String): Boolean =
        geohash.isEmpty() || geohash.all { it in GEOHASH_ALPHABET }

    fun verifyEd25519(signature: ByteArray, message: ByteArray, publicKey: ByteArray): Boolean {
        if (signature.size != SIGNATURE_LENGTH || publicKey.size != SIGNING_KEY_LENGTH) return false
        return try {
            val signer = Ed25519Signer()
            signer.init(false, Ed25519PublicKeyParameters(publicKey, 0))
            signer.update(message, 0, message.size)
            signer.verifySignature(signature)
        } catch (_: Exception) {
            false
        }
    }

    fun u64(value: Long): ByteArray = ByteBuffer.allocate(8).putLong(value).array()

    /** Big-endian u64; values that do not fit a non-negative [Long] are rejected (fail closed). */
    private fun u64ToLong(v: ByteArray): Long? {
        if (v.size != 8) return null
        val x = ByteBuffer.wrap(v).long
        return if (x < 0) null else x
    }

    private fun putTlv(out: ByteArrayOutputStream, type: Int, value: ByteArray) {
        out.write(type)
        out.write((value.size ushr 8) and 0xFF)
        out.write(value.size and 0xFF)
        out.write(value)
    }

    private fun appendContext(out: ByteArrayOutputStream, context: String) {
        val bytes = context.toByteArray(Charsets.UTF_8)
        out.write(minOf(bytes.size, 255))
        out.write(bytes, 0, minOf(bytes.size, 255))
    }

    private fun appendLengthPrefixed(out: ByteArrayOutputStream, value: ByteArray) {
        val n = minOf(value.size, 0xFFFF)
        out.write((n ushr 8) and 0xFF)
        out.write(n and 0xFF)
        out.write(value, 0, n)
    }

    private fun strictUtf8(v: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(v))
            .toString()
    } catch (_: CharacterCodingException) {
        null
    }
}
