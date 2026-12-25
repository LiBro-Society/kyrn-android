package app.kyrn.link.crypto

import org.bouncycastle.crypto.InvalidCipherTextException
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.KeyParameter
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class LinkCipherChannel private constructor(
    private val input: InputStream,
    private val output: OutputStream,
    val role: LinkRole,
    private val _transcriptHash: ByteArray,
    private val sendKey: ByteArray,
    private val recvKey: ByteArray,
    initialSendSeq: Long,
    initialRecvSeq: Long
) : Closeable {
    constructor(
        input: InputStream,
        output: OutputStream,
        sessionKeys: LinkSessionKeys
    ) : this(
        input = input,
        output = output,
        role = sessionKeys.role,
        _transcriptHash = sessionKeys.transcriptHash,
        sessionKeysPair = sessionKeys.consumeKeys(),
        initialSendSeq = 0L,
        initialRecvSeq = 0L
    )

    private constructor(
        input: InputStream,
        output: OutputStream,
        role: LinkRole,
        _transcriptHash: ByteArray,
        sessionKeysPair: Pair<ByteArray, ByteArray>,
        initialSendSeq: Long,
        initialRecvSeq: Long
    ) : this(
        input = input,
        output = output,
        role = role,
        _transcriptHash = _transcriptHash,
        sendKey = sessionKeysPair.first,
        recvKey = sessionKeysPair.second,
        initialSendSeq = initialSendSeq,
        initialRecvSeq = initialRecvSeq
    )

    private val sendLock = Any()
    private val recvLock = Any()
    private val sendKeyLock = Any()
    private val recvKeyLock = Any()

    private val sendCipher = ChaCha20Poly1305()
    private val recvCipher = ChaCha20Poly1305()
    private var sendCipherInitialized = false
    private var recvCipherInitialized = false

    private val nextSendSeq = AtomicLong(initialSendSeq)
    private val nextRecvSeq = AtomicLong(initialRecvSeq)
    private val helloClaimed = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)

    val isClosed: Boolean
        get() = closed.get()

    val transcriptHash: ByteArray
        get() = _transcriptHash.copyOf()

    fun sendSeq(): Long = nextSendSeq.get()

    fun recvSeq(): Long = nextRecvSeq.get()

    internal fun claimHelloSlot(): Boolean =
        !closed.get() &&
            helloClaimed.compareAndSet(false, true) &&
            nextSendSeq.get() == 0L &&
            nextRecvSeq.get() == 0L

    internal fun sendHelloRecord(plaintext: ByteArray) {
        sendRecordInternal(plaintext, requiredSeq = 0L)
    }

    internal fun recvHelloRecord(): ByteArray = recvRecordInternal(requiredSeq = 0L)

    fun sendRecord(plaintext: ByteArray) {
        sendRecordInternal(plaintext, requiredSeq = null)
    }

    private fun sendRecordInternal(plaintext: ByteArray, requiredSeq: Long?) {
        synchronized(sendLock) {
            if (closed.get()) {
                throw LinkChannelException("Channel is closed")
            }
            if (plaintext.size < LinkCryptoConstants.MIN_RECORD_PLAINTEXT_BYTES ||
                plaintext.size > LinkCryptoConstants.MAX_RECORD_PLAINTEXT_BYTES
            ) {
                failClosed()
                throw LinkChannelException("Record plaintext length out of range")
            }

            val seq = nextSendSeq.get()
            if (requiredSeq != null && seq != requiredSeq) {
                failClosed()
                throw LinkChannelException("Outbound record sequence mismatch")
            }
            if (seq >= LinkCryptoConstants.MAX_RECORDS_PER_LINK) {
                failClosed()
                throw LinkChannelException("Outbound record limit reached")
            }

            val ciphertextLen = plaintext.size + LinkCryptoConstants.AEAD_TAG_BYTES
            val nonce = buildNonce(role.sendDirection, seq)
            val aad = buildAad(role.sendDirection, seq, ciphertextLen)
            val frame = ByteArray(LinkCryptoConstants.RECORD_LENGTH_PREFIX_BYTES + ciphertextLen)
            LinkCryptoConstants.putIntBE(frame, 0, ciphertextLen)

            try {
                synchronized(sendKeyLock) {
                    if (closed.get()) {
                        throw LinkChannelException("Channel is closed")
                    }
                    nextSendSeq.set(seq + 1L)
                    val keyParam = if (sendCipherInitialized) null else KeyParameter(sendKey)
                    try {
                        sendCipher.init(true, AEADParameters(keyParam, MAC_BITS, nonce, aad))
                    } finally {
                        keyParam?.key?.fill(0)
                    }
                    sendCipherInitialized = true
                    var outOff = LinkCryptoConstants.RECORD_LENGTH_PREFIX_BYTES
                    outOff += sendCipher.processBytes(plaintext, 0, plaintext.size, frame, outOff)
                    outOff += sendCipher.doFinal(frame, outOff)
                    if (outOff != frame.size) {
                        throw LinkChannelException("Unexpected AEAD ciphertext length")
                    }
                }

                if (closed.get()) {
                    throw LinkChannelException("Channel is closed")
                }
                output.write(frame)
                output.flush()
            } catch (e: LinkChannelException) {
                failClosed()
                throw e
            } catch (t: Throwable) {
                failClosed()
                if (t is Error) throw t
                throw LinkChannelException("Failed to send encrypted record", t)
            } finally {
                nonce.fill(0)
            }
        }
    }

    fun recvRecord(): ByteArray = recvRecordInternal(requiredSeq = null)

    private fun recvRecordInternal(requiredSeq: Long?): ByteArray {
        synchronized(recvLock) {
            if (closed.get()) {
                throw LinkChannelException("Channel is closed")
            }
            val seq = nextRecvSeq.get()
            if (requiredSeq != null && seq != requiredSeq) {
                failClosed()
                throw LinkChannelException("Inbound record sequence mismatch")
            }
            if (seq >= LinkCryptoConstants.MAX_RECORDS_PER_LINK) {
                failClosed()
                throw LinkChannelException("Inbound record limit reached")
            }

            val lenPrefix = ByteArray(LinkCryptoConstants.RECORD_LENGTH_PREFIX_BYTES)
            val nonce = buildNonce(role.recvDirection, seq)
            var plaintext: ByteArray? = null
            try {
                readExact(lenPrefix)
                val ciphertextLen = LinkCryptoConstants.getIntBE(lenPrefix, 0)
                if (ciphertextLen < LinkCryptoConstants.MIN_RECORD_CIPHERTEXT_BYTES ||
                    ciphertextLen > LinkCryptoConstants.MAX_RECORD_CIPHERTEXT_BYTES
                ) {
                    throw LinkChannelException("Record ciphertext length out of range")
                }

                val ciphertext = ByteArray(ciphertextLen)
                readExact(ciphertext)

                val aad = buildAad(role.recvDirection, seq, ciphertextLen)
                val decrypted = ByteArray(ciphertextLen - LinkCryptoConstants.AEAD_TAG_BYTES)
                plaintext = decrypted

                synchronized(recvKeyLock) {
                    if (closed.get()) {
                        throw LinkChannelException("Channel is closed")
                    }
                    val keyParam = if (recvCipherInitialized) null else KeyParameter(recvKey)
                    try {
                        recvCipher.init(false, AEADParameters(keyParam, MAC_BITS, nonce, aad))
                    } finally {
                        keyParam?.key?.fill(0)
                    }
                    recvCipherInitialized = true
                    var outLen = recvCipher.processBytes(ciphertext, 0, ciphertext.size, decrypted, 0)
                    outLen += recvCipher.doFinal(decrypted, outLen)
                    if (outLen != decrypted.size) {
                        throw LinkChannelException("Unexpected AEAD plaintext length")
                    }
                    nextRecvSeq.set(seq + 1L)
                }

                plaintext = null
                return decrypted
            } catch (e: InvalidCipherTextException) {
                plaintext?.fill(0)
                failClosed()
                throw LinkChannelException("Record authentication failed", e)
            } catch (e: LinkChannelException) {
                plaintext?.fill(0)
                failClosed()
                throw e
            } catch (t: Throwable) {
                plaintext?.fill(0)
                failClosed()
                if (t is Error) throw t
                throw LinkChannelException("Failed to receive encrypted record", t)
            } finally {
                plaintext?.fill(0)
                nonce.fill(0)
            }
        }
    }

    override fun close() {
        failClosed()
    }

    private fun failClosed() {
        closed.set(true)
        try {
            try {
                input.close()
            } catch (_: Exception) {
            }
            try {
                output.close()
            } catch (_: Exception) {
            }
        } finally {
            synchronized(sendKeyLock) {
                sendKey.fill(0)
                wipeCipherState(sendCipher)
                sendCipherInitialized = false
            }
            synchronized(recvKeyLock) {
                recvKey.fill(0)
                wipeCipherState(recvCipher)
                recvCipherInitialized = false
            }
        }
    }

    private fun wipeCipherState(cipher: ChaCha20Poly1305) {
        try {
            cipher.init(true, AEADParameters(KeyParameter(ZERO_KEY), MAC_BITS, WIPE_NONCE, null))
            cipher.reset()
        } catch (_: Exception) {
            try {
                cipher.reset()
            } catch (_: Exception) {
            }
        }
    }

    private fun readExact(dst: ByteArray) {
        var pos = 0
        while (pos < dst.size) {
            val read = try {
                input.read(dst, pos, dst.size - pos)
            } catch (e: IOException) {
                throw LinkChannelException("I/O error reading encrypted record", e)
            }
            if (read <= 0) {
                throw LinkChannelException("Unexpected EOF reading encrypted record")
            }
            pos += read
        }
    }

    internal fun rawKeyArraysForZeroizationCheck(): Pair<ByteArray, ByteArray> = sendKey to recvKey

    override fun toString(): String = "LinkCipherChannel(role=$role, closed=${closed.get()})"

    companion object {
        private const val MAC_BITS = LinkCryptoConstants.AEAD_TAG_BYTES * 8
        private val ZERO_KEY = ByteArray(LinkCryptoConstants.SESSION_KEY_BYTES)
        private val WIPE_NONCE = ByteArray(LinkCryptoConstants.AEAD_NONCE_BYTES) { 0xFF.toByte() }

        internal fun buildNonce(directionByte: UByte, seq: Long): ByteArray {
            val nonce = ByteArray(LinkCryptoConstants.AEAD_NONCE_BYTES)
            nonce[0] = 0
            nonce[1] = 0
            nonce[2] = 0
            nonce[3] = directionByte.toByte()
            LinkCryptoConstants.putLongBE(nonce, 4, seq)
            return nonce
        }

        internal fun buildAad(directionByte: UByte, seq: Long, ciphertextLen: Int): ByteArray {
            val aad = ByteArray(LinkCryptoConstants.RECORD_AAD_BYTES)
            aad[0] = LinkCryptoConstants.PROTO_VERSION.toByte()
            aad[1] = LinkCryptoConstants.SUITE_ID.toByte()
            aad[2] = directionByte.toByte()
            LinkCryptoConstants.putLongBE(aad, 3, seq)
            LinkCryptoConstants.putIntBE(aad, 11, ciphertextLen)
            return aad
        }

        internal fun createForTest(
            input: InputStream,
            output: OutputStream,
            sessionKeys: LinkSessionKeys,
            initialSendSeq: Long = 0L,
            initialRecvSeq: Long = 0L
        ): LinkCipherChannel {
            require(initialSendSeq in 0L..LinkCryptoConstants.MAX_RECORDS_PER_LINK)
            require(initialRecvSeq in 0L..LinkCryptoConstants.MAX_RECORDS_PER_LINK)
            val pair = sessionKeys.consumeKeys()
            return LinkCipherChannel(
                input = input,
                output = output,
                role = sessionKeys.role,
                _transcriptHash = sessionKeys.transcriptHash,
                sendKey = pair.first,
                recvKey = pair.second,
                initialSendSeq = initialSendSeq,
                initialRecvSeq = initialRecvSeq
            )
        }
    }
}
