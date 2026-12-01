package com.bitchat.android.board

import com.bitchat.android.mesh.PeerInfo
import com.bitchat.android.protocol.BitchatPacket
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer

internal const val DAY_MS = 24L * 60L * 60L * 1000L

internal fun hexBytes(hex: String): ByteArray =
    ByteArray(hex.length / 2) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }

internal fun peerIdBytes(hex: String): ByteArray = hexBytes(hex)

/** A deterministic Ed25519 author for tests. */
internal class TestAuthor(seedStart: Int) {
    val seed = ByteArray(32) { (seedStart + it).toByte() }
    private val priv = Ed25519PrivateKeyParameters(seed, 0)
    val publicKey: ByteArray = priv.generatePublicKey().encoded

    fun sign(message: ByteArray): ByteArray {
        val signer = Ed25519Signer()
        signer.init(true, priv)
        signer.update(message, 0, message.size)
        return signer.generateSignature()
    }

    // n in the first two bytes so ids never collide for n up to 65535
    fun postId(n: Int): ByteArray = ByteArray(BoardWire.POST_ID_LENGTH) {
        when (it) { 0 -> (n shr 8).toByte(); 1 -> n.toByte(); else -> it.toByte() }
    }

    fun post(
        text: String,
        createdAtMs: Long,
        n: Int = 1,
        lifetimeMs: Long = BoardWire.MAX_LIFETIME_MS,
        geohash: String = "",
        nickname: String = "tester",
        flags: Int = 0
    ): BoardWire.Post {
        val id = postId(n)
        val expires = createdAtMs + lifetimeMs
        val sig = sign(BoardWire.postSigningBytes(id, geohash, text, publicKey, nickname, createdAtMs, expires, flags))
        return BoardWire.Post(id, geohash, text, publicKey, nickname, createdAtMs, expires, flags, sig)
    }

    fun tombstone(postId: ByteArray, deletedAtMs: Long): BoardWire.Tombstone =
        BoardWire.Tombstone(
            postId, publicKey, deletedAtMs,
            sign(BoardWire.tombstoneSigningBytes(postId, deletedAtMs))
        )

    fun peerInfo(
        peerHex: String,
        nickname: String = "tester",
        connected: Boolean = true,
        direct: Boolean = true,
        verified: Boolean = true,
        account: String? = null
    ) = PeerInfo(
        id = peerHex,
        nickname = nickname,
        isConnected = connected,
        isDirectConnection = direct,
        noisePublicKey = null,
        signingPublicKey = publicKey,
        isVerifiedNickname = verified,
        lastSeen = 0L,
        boundNostrPubkeyHex = account
    )
}

/** `0x23` packet carrying [payload], as it arrives from a peer. */
internal fun boardPacket(payload: ByteArray, senderHex: String, tsMs: Long, ttl: UByte = 7u) = BitchatPacket(
    version = 1u,
    type = 0x23u,
    senderID = peerIdBytes(senderHex),
    recipientID = null,
    timestamp = tsMs.toULong(),
    payload = payload,
    signature = null,
    ttl = ttl
)
