package app.kyrn.link.crypto

import app.kyrn.nostr.NostrKeyCrypto
import org.bouncycastle.util.Arrays
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest

interface LinkHelloSigner : Closeable {
    val accountPubkeyBytes: ByteArray

    fun signDigest(digest32: ByteArray): ByteArray

    override fun close() {}
}

class InMemoryLinkHelloSigner private constructor(
    private val privateKeyBytes: ByteArray
) : LinkHelloSigner {
    private val lock = Any()
    private val pubkeyBytes: ByteArray = NostrKeyCrypto.derivePublicKeyBytes(privateKeyBytes)
    @Volatile
    private var closed: Boolean = false

    override val accountPubkeyBytes: ByteArray
        get() = pubkeyBytes.copyOf()

    override fun signDigest(digest32: ByteArray): ByteArray = synchronized(lock) {
        if (closed) {
            throw LinkHelloException("HELLO signer is closed")
        }
        if (digest32.size != 32) {
            throw LinkHelloException("HELLO digest must be 32 bytes")
        }
        NostrKeyCrypto.schnorrSignBytes(digest32, privateKeyBytes)
    }

    override fun close() {
        synchronized(lock) {
            closed = true
            privateKeyBytes.fill(0)
        }
    }

    internal fun rawPrivateKeyForZeroizationCheck(): ByteArray = privateKeyBytes

    override fun toString(): String = "InMemoryLinkHelloSigner(closed=$closed)"

    companion object {
        fun generate(): InMemoryLinkHelloSigner =
            InMemoryLinkHelloSigner(NostrKeyCrypto.generatePrivateKeyBytes())

        fun fromPrivateKeyBytes(privateKeyBytes: ByteArray): InMemoryLinkHelloSigner {
            require(NostrKeyCrypto.isValidPrivateKeyBytes(privateKeyBytes)) {
                "Invalid secp256k1 private key"
            }
            return InMemoryLinkHelloSigner(privateKeyBytes.copyOf())
        }
    }
}

class VerifiedHello internal constructor(
    val role: LinkRole,
    val capabilities: UByte,
    val unixTsSec: Long,
    private val _accountPubkeyBytes: ByteArray,
    val accountPubkeyHex: String,
    val peerId: String,
    val nickname: String
) {
    val accountPubkeyBytes: ByteArray
        get() = _accountPubkeyBytes.copyOf()

    val isGatewayOnline: Boolean
        get() = (capabilities.toInt() and LinkCryptoConstants.CAP_GATEWAY_ONLINE.toInt()) != 0

    val isGatewayKaspa: Boolean
        get() = (capabilities.toInt() and LinkCryptoConstants.CAP_GATEWAY_KASPA.toInt()) != 0

    override fun toString(): String =
        "VerifiedHello(role=$role, gatewayOnline=$isGatewayOnline, gatewayKaspa=$isGatewayKaspa)"
}

object LinkHello {
    private val LABEL_HELLO_BYTES = LinkCryptoConstants.LABEL_HELLO.toByteArray(Charsets.US_ASCII)

    fun computeDigest(
        suiteVer: UByte,
        transcriptHash: ByteArray,
        roleByte: UByte,
        unixTsSec: Long
    ): ByteArray {
        if (transcriptHash.size != LinkCryptoConstants.TRANSCRIPT_HASH_BYTES) {
            throw LinkHelloException("Invalid transcript hash length")
        }
        val tsBytes = ByteArray(8)
        LinkCryptoConstants.putLongBE(tsBytes, 0, unixTsSec)
        val md = MessageDigest.getInstance("SHA-256")
        md.update(LABEL_HELLO_BYTES)
        md.update(suiteVer.toByte())
        md.update(transcriptHash)
        md.update(roleByte.toByte())
        md.update(tsBytes)
        return md.digest()
    }

    fun buildPayload(
        localRole: LinkRole,
        transcriptHash: ByteArray,
        signer: LinkHelloSigner,
        capabilities: UByte = 0u,
        nickname: String = "",
        unixTsSec: Long = System.currentTimeMillis() / 1_000L
    ): ByteArray {
        val pubkey = signer.accountPubkeyBytes
        if (pubkey.size != LinkCryptoConstants.HELLO_PUBKEY_BYTES) {
            throw LinkHelloException("Signer account pubkey must be 32 bytes")
        }
        val digest = computeDigest(
            suiteVer = LinkCryptoConstants.HELLO_SUITE_BIP340,
            transcriptHash = transcriptHash,
            roleByte = localRole.wireByte,
            unixTsSec = unixTsSec
        )
        val sig = signer.signDigest(digest)
        if (sig.size != LinkCryptoConstants.HELLO_SIG_BYTES) {
            throw LinkHelloException("Signer returned invalid Schnorr signature length")
        }

        val nickBytes = sanitizeNicknameToUtf8(nickname)
        val wireCaps = (capabilities.toInt() and LinkCryptoConstants.CAP_KNOWN_MASK.toInt()).toByte()
        val out = ByteArray(LinkCryptoConstants.HELLO_MIN_BYTES + nickBytes.size)
        out[0] = LinkCryptoConstants.HELLO_VERSION.toByte()
        out[1] = LinkCryptoConstants.HELLO_SUITE_BIP340.toByte()
        out[2] = localRole.wireByte.toByte()
        out[3] = wireCaps
        LinkCryptoConstants.putLongBE(out, 4, unixTsSec)
        System.arraycopy(pubkey, 0, out, 12, LinkCryptoConstants.HELLO_PUBKEY_BYTES)
        System.arraycopy(sig, 0, out, 44, LinkCryptoConstants.HELLO_SIG_BYTES)
        LinkCryptoConstants.putUShortBE(out, 108, nickBytes.size)
        if (nickBytes.isNotEmpty()) {
            System.arraycopy(nickBytes, 0, out, 110, nickBytes.size)
        }
        return out
    }

    fun parseAndVerifyPayload(
        payload: ByteArray,
        expectedRemoteRole: LinkRole,
        transcriptHash: ByteArray,
        ownAccountPubkey: ByteArray
    ): VerifiedHello {
        if (transcriptHash.size != LinkCryptoConstants.TRANSCRIPT_HASH_BYTES) {
            throw LinkHelloException("Invalid transcript hash length")
        }
        if (ownAccountPubkey.size != LinkCryptoConstants.HELLO_PUBKEY_BYTES) {
            throw LinkHelloException("Invalid local account pubkey length")
        }
        if (payload.size < LinkCryptoConstants.HELLO_MIN_BYTES ||
            payload.size > LinkCryptoConstants.HELLO_MAX_BYTES
        ) {
            throw LinkHelloException("Invalid HELLO payload length")
        }
        if (payload[0].toUByte() != LinkCryptoConstants.HELLO_VERSION) {
            throw LinkHelloException("Unsupported HELLO version")
        }
        val suiteVer = payload[1].toUByte()
        if (suiteVer != LinkCryptoConstants.HELLO_SUITE_BIP340) {
            throw LinkHelloException("Unsupported HELLO signature suite")
        }
        val roleByte = payload[2].toUByte()
        if (roleByte != expectedRemoteRole.wireByte) {
            throw LinkHelloException("Unexpected HELLO role")
        }
        val capabilities = (payload[3].toInt() and LinkCryptoConstants.CAP_KNOWN_MASK.toInt()).toUByte()
        val unixTsSec = LinkCryptoConstants.getLongBE(payload, 4)
        val accountPubkey = payload.copyOfRange(12, 44)
        val schnorrSig = payload.copyOfRange(44, 108)
        val nickLen = LinkCryptoConstants.getUShortBE(payload, 108)
        if (nickLen > LinkCryptoConstants.HELLO_MAX_NICKNAME_BYTES) {
            throw LinkHelloException("HELLO nickname length exceeds maximum")
        }
        if (payload.size != LinkCryptoConstants.HELLO_MIN_BYTES + nickLen) {
            throw LinkHelloException("HELLO payload length mismatch")
        }

        val nickname = decodeStrictNickname(payload, 110, nickLen)

        if (Arrays.constantTimeAreEqual(accountPubkey, ownAccountPubkey)) {
            throw LinkHelloException("Self-loop HELLO rejected")
        }

        val digest = computeDigest(
            suiteVer = suiteVer,
            transcriptHash = transcriptHash,
            roleByte = roleByte,
            unixTsSec = unixTsSec
        )
        if (!NostrKeyCrypto.schnorrVerifyBytes(digest, schnorrSig, accountPubkey)) {
            throw LinkHelloException("Invalid HELLO BIP-340 signature")
        }

        val pubkeyHex = accountPubkey.toHexString()
        return VerifiedHello(
            role = expectedRemoteRole,
            capabilities = capabilities,
            unixTsSec = unixTsSec,
            _accountPubkeyBytes = accountPubkey,
            accountPubkeyHex = pubkeyHex,
            peerId = pubkeyHex.take(16),
            nickname = nickname
        )
    }

    fun wrapHelloFrame(helloPayload: ByteArray): ByteArray {
        if (helloPayload.size < LinkCryptoConstants.HELLO_MIN_BYTES ||
            helloPayload.size > LinkCryptoConstants.HELLO_MAX_BYTES
        ) {
            throw LinkHelloException("HELLO payload length out of range")
        }
        val out = ByteArray(LinkCryptoConstants.FRAME_HEADER_BYTES + helloPayload.size)
        out[0] = LinkCryptoConstants.FRAME_VERSION.toByte()
        out[1] = LinkCryptoConstants.FRAME_TYPE_HELLO.toByte()
        LinkCryptoConstants.putIntBE(out, 2, helloPayload.size)
        System.arraycopy(helloPayload, 0, out, LinkCryptoConstants.FRAME_HEADER_BYTES, helloPayload.size)
        return out
    }

    fun unwrapHelloFrame(frameBytes: ByteArray): ByteArray {
        val minFrame = LinkCryptoConstants.FRAME_HEADER_BYTES + LinkCryptoConstants.HELLO_MIN_BYTES
        val maxFrame = LinkCryptoConstants.FRAME_HEADER_BYTES + LinkCryptoConstants.HELLO_MAX_BYTES
        if (frameBytes.size < minFrame || frameBytes.size > maxFrame) {
            throw LinkHelloException("Invalid HELLO frame size")
        }
        if (frameBytes[0].toUByte() != LinkCryptoConstants.FRAME_VERSION) {
            throw LinkHelloException("Unsupported frame version in HELLO")
        }
        if (frameBytes[1].toUByte() != LinkCryptoConstants.FRAME_TYPE_HELLO) {
            throw LinkHelloException("Expected HELLO frame type")
        }
        val payloadLen = LinkCryptoConstants.getIntBE(frameBytes, 2)
        if (payloadLen < LinkCryptoConstants.HELLO_MIN_BYTES ||
            payloadLen > LinkCryptoConstants.HELLO_MAX_BYTES ||
            payloadLen != frameBytes.size - LinkCryptoConstants.FRAME_HEADER_BYTES
        ) {
            throw LinkHelloException("HELLO frame length mismatch")
        }
        return frameBytes.copyOfRange(LinkCryptoConstants.FRAME_HEADER_BYTES, frameBytes.size)
    }

    fun exchangeAndVerifyHello(
        channel: LinkCipherChannel,
        localRole: LinkRole,
        transcriptHash: ByteArray,
        signer: LinkHelloSigner,
        capabilities: UByte = 0u,
        nickname: String = "",
        unixTsSec: Long = System.currentTimeMillis() / 1_000L
    ): VerifiedHello {
        try {
            if (channel.role != localRole) {
                throw LinkHelloException("Channel role mismatch")
            }
            if (!Arrays.constantTimeAreEqual(channel.transcriptHash, transcriptHash)) {
                throw LinkHelloException("Channel transcript hash mismatch")
            }
            if (!channel.claimHelloSlot()) {
                throw LinkHelloException("HELLO must run strictly once as record seq 0")
            }

            val ownPubkey = signer.accountPubkeyBytes
            if (localRole == LinkRole.INITIATOR) {
                val localPayload = buildPayload(
                    localRole = localRole,
                    transcriptHash = transcriptHash,
                    signer = signer,
                    capabilities = capabilities,
                    nickname = nickname,
                    unixTsSec = unixTsSec
                )
                channel.sendHelloRecord(wrapHelloFrame(localPayload))

                val remoteFrame = channel.recvHelloRecord()
                val remotePayload = unwrapHelloFrame(remoteFrame)
                return parseAndVerifyPayload(
                    payload = remotePayload,
                    expectedRemoteRole = localRole.expectedRemoteRole,
                    transcriptHash = transcriptHash,
                    ownAccountPubkey = ownPubkey
                )
            } else {
                val remoteFrame = channel.recvHelloRecord()
                val remotePayload = unwrapHelloFrame(remoteFrame)
                val verified = parseAndVerifyPayload(
                    payload = remotePayload,
                    expectedRemoteRole = localRole.expectedRemoteRole,
                    transcriptHash = transcriptHash,
                    ownAccountPubkey = ownPubkey
                )
                val localPayload = buildPayload(
                    localRole = localRole,
                    transcriptHash = transcriptHash,
                    signer = signer,
                    capabilities = capabilities,
                    nickname = nickname,
                    unixTsSec = unixTsSec
                )
                channel.sendHelloRecord(wrapHelloFrame(localPayload))
                return verified
            }
        } catch (e: LinkHelloException) {
            channel.close()
            throw e
        } catch (e: Exception) {
            channel.close()
            throw LinkHelloException("HELLO exchange failed", e)
        }
    }

    internal fun sanitizeNicknameToUtf8(raw: String): ByteArray {
        if (raw.isEmpty()) return ByteArray(0)
        val out = ByteArray(LinkCryptoConstants.HELLO_MAX_NICKNAME_BYTES)
        var outLen = 0
        var i = 0
        while (i < raw.length) {
            val cp = raw.codePointAt(i)
            val charCount = Character.charCount(cp)
            i += charCount
            if (isForbiddenControlCodePoint(cp)) continue
            val encoded = String(Character.toChars(cp)).toByteArray(Charsets.UTF_8)
            if (outLen + encoded.size > LinkCryptoConstants.HELLO_MAX_NICKNAME_BYTES) break
            System.arraycopy(encoded, 0, out, outLen, encoded.size)
            outLen += encoded.size
        }
        return if (outLen == 0) ByteArray(0) else out.copyOf(outLen)
    }

    private fun decodeStrictNickname(src: ByteArray, offset: Int, length: Int): String {
        if (length == 0) return ""
        val decoded = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(src, offset, length))
                .toString()
        } catch (_: CharacterCodingException) {
            throw LinkHelloException("Invalid UTF-8 in HELLO nickname")
        }
        var i = 0
        while (i < decoded.length) {
            val cp = decoded.codePointAt(i)
            if (isForbiddenControlCodePoint(cp)) {
                throw LinkHelloException("Control character in HELLO nickname")
            }
            i += Character.charCount(cp)
        }
        return decoded
    }

    private fun isForbiddenControlCodePoint(cp: Int): Boolean {
        if (Character.isISOControl(cp)) return true
        return cp == 0x061C ||
            cp == 0x200E ||
            cp == 0x200F ||
            cp == 0x2028 ||
            cp == 0x2029 ||
            cp in 0x202A..0x202E ||
            cp in 0x2066..0x2069
    }
}
