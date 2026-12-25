package app.kyrn.link.crypto

import app.kyrn.nostr.PqKeys
import org.bouncycastle.crypto.SecretWithEncapsulation
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.kems.MLKEMExtractor
import org.bouncycastle.crypto.kems.MLKEMGenerator
import org.bouncycastle.crypto.macs.HMac
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.crypto.params.MLKEMParameters
import org.bouncycastle.crypto.params.MLKEMPrivateKeyParameters
import org.bouncycastle.crypto.params.MLKEMPublicKeyParameters
import org.bouncycastle.math.ec.rfc7748.X25519
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.security.SecureRandom

class LinkSessionKeys private constructor(
    val role: LinkRole,
    private val _transcriptHash: ByteArray,
    private val _sendKey: ByteArray,
    private val _recvKey: ByteArray
) : Closeable {
    private val lock = Any()
    @Volatile
    private var destroyed: Boolean = false

    val transcriptHash: ByteArray
        get() = _transcriptHash.copyOf()

    fun isDestroyed(): Boolean = destroyed

    internal fun consumeKeys(): Pair<ByteArray, ByteArray> = synchronized(lock) {
        if (destroyed) {
            throw LinkChannelException("Session keys already consumed or destroyed")
        }
        val sendCopy = _sendKey.copyOf()
        val recvCopy = _recvKey.copyOf()
        _sendKey.fill(0)
        _recvKey.fill(0)
        destroyed = true
        sendCopy to recvCopy
    }

    internal fun copySendKeyForTest(): ByteArray = synchronized(lock) {
        check(!destroyed) { "Session keys destroyed" }
        _sendKey.copyOf()
    }

    internal fun copyRecvKeyForTest(): ByteArray = synchronized(lock) {
        check(!destroyed) { "Session keys destroyed" }
        _recvKey.copyOf()
    }

    internal fun rawKeyArraysForZeroizationCheck(): Pair<ByteArray, ByteArray> = _sendKey to _recvKey

    fun destroy() {
        synchronized(lock) {
            _sendKey.fill(0)
            _recvKey.fill(0)
            destroyed = true
        }
    }

    override fun close() {
        destroy()
    }

    override fun toString(): String = "LinkSessionKeys(role=$role, destroyed=$destroyed)"

    companion object {
        internal fun create(
            role: LinkRole,
            transcriptHash: ByteArray,
            sendKey: ByteArray,
            recvKey: ByteArray
        ): LinkSessionKeys {
            require(transcriptHash.size == LinkCryptoConstants.TRANSCRIPT_HASH_BYTES)
            require(sendKey.size == LinkCryptoConstants.SESSION_KEY_BYTES)
            require(recvKey.size == LinkCryptoConstants.SESSION_KEY_BYTES)
            return LinkSessionKeys(role, transcriptHash, sendKey, recvKey)
        }
    }
}

class ParsedClientInit internal constructor(
    val initNonce: ByteArray,
    val x25519PublicKey: ByteArray,
    val mlkemPublicKey: MLKEMPublicKeyParameters,
    val rawBytes: ByteArray
) {
    override fun toString(): String = "ParsedClientInit(bytes=${rawBytes.size})"
}

class ParsedServerResp internal constructor(
    val respNonce: ByteArray,
    val x25519PublicKey: ByteArray,
    val mlkemCiphertext: ByteArray,
    val rawBytes: ByteArray
) {
    override fun toString(): String = "ParsedServerResp(bytes=${rawBytes.size})"
}

object LinkHandshake {
    private val MAGIC_BYTES = LinkCryptoConstants.MAGIC
    private val LABEL_HANDSHAKE_BYTES = LinkCryptoConstants.LABEL_HANDSHAKE.toByteArray(Charsets.US_ASCII)
    private val LABEL_KEY_I2R_BYTES = LinkCryptoConstants.LABEL_KEY_I2R.toByteArray(Charsets.US_ASCII)
    private val LABEL_KEY_R2I_BYTES = LinkCryptoConstants.LABEL_KEY_R2I.toByteArray(Charsets.US_ASCII)
    private val ZERO_32 = ByteArray(LinkCryptoConstants.SESSION_KEY_BYTES)
    private const val MLKEM_SEED_BYTES = 64
    private const val MLKEM_ENCAPS_RAND_BYTES = 32
    private const val ANONYMOUS_PEER_KEY = "__anonymous__"

    private val defaultRandom = SecureRandom()

    fun initiate(
        input: InputStream,
        output: OutputStream,
        random: SecureRandom = defaultRandom
    ): LinkSessionKeys = initiateInternal(input, output, random, null)

    internal fun initiateInternal(
        input: InputStream,
        output: OutputStream,
        random: SecureRandom = defaultRandom,
        onEphemeralCreated: ((x25519Priv: ByteArray, mlkemSk: MLKEMPrivateKeyParameters) -> Unit)? = null
    ): LinkSessionKeys {
        val x25519Priv = ByteArray(LinkCryptoConstants.X25519_KEY_BYTES)
        val x25519Pub = ByteArray(LinkCryptoConstants.X25519_KEY_BYTES)
        val initNonce = ByteArray(LinkCryptoConstants.HANDSHAKE_NONCE_BYTES)
        val ssX25519 = ByteArray(LinkCryptoConstants.SHARED_SECRET_BYTES)
        val mlkemSeed = ByteArray(MLKEM_SEED_BYTES)
        var mlkemSk: MLKEMPrivateKeyParameters? = null
        var ssMlkem: ByteArray? = null
        try {
            random.nextBytes(initNonce)
            X25519.generatePrivateKey(random, x25519Priv)
            X25519.generatePublicKey(x25519Priv, 0, x25519Pub, 0)

            random.nextBytes(mlkemSeed)
            val sk = MLKEMPrivateKeyParameters(MLKEMParameters.ml_kem_768, mlkemSeed)
            mlkemSk = sk
            onEphemeralCreated?.invoke(x25519Priv, sk)

            val mlkemEk = sk.publicKey
            val clientInitBytes = encodeClientInit(initNonce, x25519Pub, mlkemEk)

            try {
                output.write(clientInitBytes)
                output.flush()
            } catch (e: IOException) {
                throw LinkHandshakeException("Failed to write ClientInit", e)
            }

            val serverRespBytes = readHandshakeMessage(input, LinkCryptoConstants.SERVER_RESP_BYTES)
            val parsedResp = parseServerResp(serverRespBytes)

            val agreed = X25519.calculateAgreement(
                x25519Priv,
                0,
                parsedResp.x25519PublicKey,
                0,
                ssX25519,
                0
            )
            if (!agreed || isAllZeroConstantTime(ssX25519)) {
                throw LinkHandshakeException("Rejected invalid X25519 shared secret")
            }

            val extracted = try {
                MLKEMExtractor(sk).extractSecret(parsedResp.mlkemCiphertext)
            } catch (e: Exception) {
                throw LinkHandshakeException("ML-KEM-768 decapsulation failed", e)
            }
            ssMlkem = extracted
            if (extracted.size != LinkCryptoConstants.SHARED_SECRET_BYTES) {
                throw LinkHandshakeException("Unexpected ML-KEM-768 shared secret length")
            }

            return deriveSessionKeys(
                role = LinkRole.INITIATOR,
                clientInitBytes = clientInitBytes,
                serverRespBytes = serverRespBytes,
                ssX25519 = ssX25519,
                ssMlkem = extracted
            )
        } finally {
            x25519Priv.fill(0)
            mlkemSeed.fill(0)
            ssX25519.fill(0)
            ssMlkem?.fill(0)
            try {
                mlkemSk?.destroy()
            } catch (_: Exception) {
            }
        }
    }

    fun respond(
        input: InputStream,
        output: OutputStream,
        throttle: LinkHandshakeThrottle? = null,
        peerKey: String? = null,
        random: SecureRandom = defaultRandom
    ): LinkSessionKeys = respondInternal(input, output, throttle, peerKey, random, null)

    internal fun respondInternal(
        input: InputStream,
        output: OutputStream,
        throttle: LinkHandshakeThrottle? = null,
        peerKey: String? = null,
        random: SecureRandom = defaultRandom,
        onEphemeralCreated: ((x25519Priv: ByteArray) -> Unit)? = null
    ): LinkSessionKeys {
        val effectivePeerKey = if (throttle != null) {
            peerKey?.takeIf { it.isNotBlank() } ?: ANONYMOUS_PEER_KEY
        } else {
            null
        }
        var handshakePermit: LinkHandshakeThrottle.HandshakePermit? = null
        var handshakeSucceeded = false
        if (throttle != null && effectivePeerKey != null) {
            handshakePermit = throttle.acquireHandshakePermit(effectivePeerKey)
                ?: throw LinkThrottleRejectedException("Handshake rejected by throttle")
        }

        val x25519Priv = ByteArray(LinkCryptoConstants.X25519_KEY_BYTES)
        val x25519Pub = ByteArray(LinkCryptoConstants.X25519_KEY_BYTES)
        val respNonce = ByteArray(LinkCryptoConstants.HANDSHAKE_NONCE_BYTES)
        val ssX25519 = ByteArray(LinkCryptoConstants.SHARED_SECRET_BYTES)
        val kemRand = ByteArray(MLKEM_ENCAPS_RAND_BYTES)
        var encapsulated: SecretWithEncapsulation? = null
        var ssMlkem: ByteArray? = null
        try {
            val clientInitBytes = readHandshakeMessage(input, LinkCryptoConstants.CLIENT_INIT_BYTES)
            val parsedInit = parseClientInit(clientInitBytes)

            random.nextBytes(respNonce)
            X25519.generatePrivateKey(random, x25519Priv)
            onEphemeralCreated?.invoke(x25519Priv)
            X25519.generatePublicKey(x25519Priv, 0, x25519Pub, 0)

            val agreed = X25519.calculateAgreement(
                x25519Priv,
                0,
                parsedInit.x25519PublicKey,
                0,
                ssX25519,
                0
            )
            if (!agreed || isAllZeroConstantTime(ssX25519)) {
                throw LinkHandshakeException("Rejected invalid X25519 shared secret")
            }

            random.nextBytes(kemRand)
            val kemResult = try {
                MLKEMGenerator.internalGenerateEncapsulated(parsedInit.mlkemPublicKey, kemRand)
            } catch (e: Exception) {
                throw LinkHandshakeException("ML-KEM-768 encapsulation failed", e)
            }
            encapsulated = kemResult

            val respCt = kemResult.encapsulation
            val kemSecret = kemResult.secret
            ssMlkem = kemSecret
            if (respCt.size != LinkCryptoConstants.MLKEM768_CT_BYTES ||
                kemSecret.size != LinkCryptoConstants.SHARED_SECRET_BYTES
            ) {
                throw LinkHandshakeException("Unexpected ML-KEM-768 encapsulation output size")
            }

            val serverRespBytes = encodeServerResp(respNonce, x25519Pub, respCt)
            try {
                output.write(serverRespBytes)
                output.flush()
            } catch (e: IOException) {
                throw LinkHandshakeException("Failed to write ServerResp", e)
            }

            val sessionKeys = deriveSessionKeys(
                role = LinkRole.RESPONDER,
                clientInitBytes = clientInitBytes,
                serverRespBytes = serverRespBytes,
                ssX25519 = ssX25519,
                ssMlkem = kemSecret
            )
            handshakeSucceeded = true
            return sessionKeys
        } finally {
            x25519Priv.fill(0)
            kemRand.fill(0)
            ssX25519.fill(0)
            ssMlkem?.fill(0)
            try {
                encapsulated?.destroy()
            } catch (_: Exception) {
            }
            handshakePermit?.release(succeeded = handshakeSucceeded)
        }
    }

    fun encodeClientInit(
        initNonce: ByteArray,
        x25519PublicKey: ByteArray,
        mlkemEncapsulationKey: ByteArray
    ): ByteArray {
        if (initNonce.size != LinkCryptoConstants.HANDSHAKE_NONCE_BYTES) {
            throw LinkHandshakeException("Invalid ClientInit nonce length")
        }
        if (x25519PublicKey.size != LinkCryptoConstants.X25519_KEY_BYTES) {
            throw LinkHandshakeException("Invalid ClientInit X25519 key length")
        }
        if (mlkemEncapsulationKey.size != LinkCryptoConstants.MLKEM768_EK_BYTES) {
            throw LinkHandshakeException("Invalid ClientInit ML-KEM-768 key length")
        }
        val out = ByteArray(LinkCryptoConstants.CLIENT_INIT_BYTES)
        writeHeader(out)
        System.arraycopy(initNonce, 0, out, 6, LinkCryptoConstants.HANDSHAKE_NONCE_BYTES)
        System.arraycopy(x25519PublicKey, 0, out, 38, LinkCryptoConstants.X25519_KEY_BYTES)
        System.arraycopy(mlkemEncapsulationKey, 0, out, 70, LinkCryptoConstants.MLKEM768_EK_BYTES)
        return out
    }

    fun parseClientInit(bytes: ByteArray): ParsedClientInit {
        if (bytes.size != LinkCryptoConstants.CLIENT_INIT_BYTES) {
            throw LinkHandshakeException("Invalid ClientInit length")
        }
        validateHeader(bytes)
        val initNonce = bytes.copyOfRange(6, 38)
        val x25519Pub = bytes.copyOfRange(38, 70)
        val mlkemEkBytes = bytes.copyOfRange(70, LinkCryptoConstants.CLIENT_INIT_BYTES)
        val mlkemPk = PqKeys.parsePublicKey(mlkemEkBytes)
            ?: throw LinkHandshakeException("Invalid ML-KEM-768 encapsulation key")
        return ParsedClientInit(
            initNonce = initNonce,
            x25519PublicKey = x25519Pub,
            mlkemPublicKey = mlkemPk,
            rawBytes = bytes.copyOf()
        )
    }

    fun encodeServerResp(
        respNonce: ByteArray,
        x25519PublicKey: ByteArray,
        mlkemCiphertext: ByteArray
    ): ByteArray {
        if (respNonce.size != LinkCryptoConstants.HANDSHAKE_NONCE_BYTES) {
            throw LinkHandshakeException("Invalid ServerResp nonce length")
        }
        if (x25519PublicKey.size != LinkCryptoConstants.X25519_KEY_BYTES) {
            throw LinkHandshakeException("Invalid ServerResp X25519 key length")
        }
        if (mlkemCiphertext.size != LinkCryptoConstants.MLKEM768_CT_BYTES) {
            throw LinkHandshakeException("Invalid ServerResp ML-KEM-768 ciphertext length")
        }
        val out = ByteArray(LinkCryptoConstants.SERVER_RESP_BYTES)
        writeHeader(out)
        System.arraycopy(respNonce, 0, out, 6, LinkCryptoConstants.HANDSHAKE_NONCE_BYTES)
        System.arraycopy(x25519PublicKey, 0, out, 38, LinkCryptoConstants.X25519_KEY_BYTES)
        System.arraycopy(mlkemCiphertext, 0, out, 70, LinkCryptoConstants.MLKEM768_CT_BYTES)
        return out
    }

    fun parseServerResp(bytes: ByteArray): ParsedServerResp {
        if (bytes.size != LinkCryptoConstants.SERVER_RESP_BYTES) {
            throw LinkHandshakeException("Invalid ServerResp length")
        }
        validateHeader(bytes)
        val respNonce = bytes.copyOfRange(6, 38)
        val x25519Pub = bytes.copyOfRange(38, 70)
        val mlkemCt = bytes.copyOfRange(70, LinkCryptoConstants.SERVER_RESP_BYTES)
        return ParsedServerResp(
            respNonce = respNonce,
            x25519PublicKey = x25519Pub,
            mlkemCiphertext = mlkemCt,
            rawBytes = bytes.copyOf()
        )
    }

    fun computeTranscriptHash(clientInitBytes: ByteArray, serverRespBytes: ByteArray): ByteArray {
        if (clientInitBytes.size != LinkCryptoConstants.CLIENT_INIT_BYTES ||
            serverRespBytes.size != LinkCryptoConstants.SERVER_RESP_BYTES
        ) {
            throw LinkHandshakeException("Invalid handshake transcript lengths")
        }
        val md = MessageDigest.getInstance("SHA-256")
        md.update(LABEL_HANDSHAKE_BYTES)
        md.update(clientInitBytes)
        md.update(serverRespBytes)
        return md.digest()
    }

    internal fun deriveSessionKeys(
        role: LinkRole,
        clientInitBytes: ByteArray,
        serverRespBytes: ByteArray,
        ssX25519: ByteArray,
        ssMlkem: ByteArray
    ): LinkSessionKeys {
        if (ssX25519.size != LinkCryptoConstants.SHARED_SECRET_BYTES ||
            ssMlkem.size != LinkCryptoConstants.SHARED_SECRET_BYTES
        ) {
            throw LinkHandshakeException("Invalid shared secret length")
        }
        if (isAllZeroConstantTime(ssX25519)) {
            throw LinkHandshakeException("Rejected all-zero X25519 shared secret")
        }
        if (isAllZeroConstantTime(ssMlkem)) {
            throw LinkHandshakeException("Rejected all-zero ML-KEM-768 shared secret")
        }

        val transcriptHash = computeTranscriptHash(clientInitBytes, serverRespBytes)
        val ikm = ByteArray(LinkCryptoConstants.SHARED_SECRET_BYTES * 2)
        val hmac = HMac(SHA256Digest())
        val prk = ByteArray(LinkCryptoConstants.SESSION_KEY_BYTES)
        var kI2r: ByteArray? = null
        var kR2i: ByteArray? = null
        try {
            System.arraycopy(ssX25519, 0, ikm, 0, LinkCryptoConstants.SHARED_SECRET_BYTES)
            System.arraycopy(
                ssMlkem,
                0,
                ikm,
                LinkCryptoConstants.SHARED_SECRET_BYTES,
                LinkCryptoConstants.SHARED_SECRET_BYTES
            )
            hmacSha256Into(hmac, key = transcriptHash, msg = ikm, counterByte = null, dst = prk)
            kI2r = ByteArray(LinkCryptoConstants.SESSION_KEY_BYTES).also {
                hmacSha256Into(hmac, key = prk, msg = LABEL_KEY_I2R_BYTES, counterByte = 0x01, dst = it)
            }
            kR2i = ByteArray(LinkCryptoConstants.SESSION_KEY_BYTES).also {
                hmacSha256Into(hmac, key = prk, msg = LABEL_KEY_R2I_BYTES, counterByte = 0x01, dst = it)
            }

            val sendKey = if (role == LinkRole.INITIATOR) kI2r else kR2i
            val recvKey = if (role == LinkRole.INITIATOR) kR2i else kI2r
            val result = LinkSessionKeys.create(role, transcriptHash, sendKey, recvKey)
            kI2r = null
            kR2i = null
            return result
        } catch (t: Throwable) {
            kI2r?.fill(0)
            kR2i?.fill(0)
            throw t
        } finally {
            ikm.fill(0)
            prk.fill(0)
            val zeroParam = KeyParameter(ZERO_32)
            hmac.init(zeroParam)
            hmac.reset()
        }
    }

    internal fun isAllZeroConstantTime(bytes: ByteArray): Boolean {
        var acc = 0
        for (b in bytes) {
            acc = acc or (b.toInt() and 0xFF)
        }
        return acc == 0
    }

    private fun hmacSha256Into(
        hmac: HMac,
        key: ByteArray,
        msg: ByteArray,
        counterByte: Byte?,
        dst: ByteArray
    ) {
        val keyParam = KeyParameter(key)
        try {
            hmac.init(keyParam)
            hmac.update(msg, 0, msg.size)
            if (counterByte != null) {
                hmac.update(counterByte)
            }
            hmac.doFinal(dst, 0)
        } finally {
            keyParam.key.fill(0)
        }
    }

    private fun writeHeader(dst: ByteArray) {
        System.arraycopy(MAGIC_BYTES, 0, dst, 0, LinkCryptoConstants.MAGIC_BYTES)
        dst[4] = LinkCryptoConstants.PROTO_VERSION.toByte()
        dst[5] = LinkCryptoConstants.SUITE_ID.toByte()
    }

    private fun validateHeader(buf: ByteArray) {
        if (buf.size < LinkCryptoConstants.HANDSHAKE_HEADER_BYTES) {
            throw LinkHandshakeException("Truncated handshake header")
        }
        if (buf[0] != MAGIC_BYTES[0] ||
            buf[1] != MAGIC_BYTES[1] ||
            buf[2] != MAGIC_BYTES[2] ||
            buf[3] != MAGIC_BYTES[3]
        ) {
            throw LinkHandshakeException("Invalid handshake magic")
        }
        if (buf[4].toUByte() != LinkCryptoConstants.PROTO_VERSION) {
            throw LinkHandshakeException("Unsupported protocol version")
        }
        if (buf[5].toUByte() != LinkCryptoConstants.SUITE_ID) {
            throw LinkHandshakeException("Unsupported cipher suite")
        }
    }

    private fun readHandshakeMessage(input: InputStream, totalLength: Int): ByteArray {
        val buf = ByteArray(totalLength)
        readExact(input, buf, 0, LinkCryptoConstants.HANDSHAKE_HEADER_BYTES)
        validateHeader(buf)
        readExact(
            input,
            buf,
            LinkCryptoConstants.HANDSHAKE_HEADER_BYTES,
            totalLength - LinkCryptoConstants.HANDSHAKE_HEADER_BYTES
        )
        return buf
    }

    private fun readExact(input: InputStream, dst: ByteArray, offset: Int, length: Int) {
        var pos = offset
        val end = offset + length
        while (pos < end) {
            val read = try {
                input.read(dst, pos, end - pos)
            } catch (e: IOException) {
                throw LinkHandshakeException("I/O error during handshake", e)
            }
            if (read <= 0) {
                throw LinkHandshakeException("Unexpected EOF during handshake")
            }
            pos += read
        }
    }
}
