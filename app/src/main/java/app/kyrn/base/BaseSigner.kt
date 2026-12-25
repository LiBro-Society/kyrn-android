package app.kyrn.base

import fr.acinq.secp256k1.Secp256k1 as NativeSecp256k1
import java.math.BigInteger

sealed class BaseSignRequest {
    abstract val recipient: String
    abstract val expectedFrom: String
    abstract val nonce: BigInteger
    abstract val maxPriorityFeePerGas: BigInteger
    abstract val maxFeePerGas: BigInteger
    abstract val gasLimit: BigInteger
    abstract val l1FeeCeilingWei: BigInteger

    data class UsdcTransfer(
        override val recipient: String,
        val amountUnits: BigInteger,
        override val expectedFrom: String,
        override val nonce: BigInteger,
        override val maxPriorityFeePerGas: BigInteger,
        override val maxFeePerGas: BigInteger,
        override val gasLimit: BigInteger,
        override val l1FeeCeilingWei: BigInteger
    ) : BaseSignRequest()

    data class EthSend(
        override val recipient: String,
        val valueWei: BigInteger,
        override val expectedFrom: String,
        override val nonce: BigInteger,
        override val maxPriorityFeePerGas: BigInteger,
        override val maxFeePerGas: BigInteger,
        override val gasLimit: BigInteger,
        override val l1FeeCeilingWei: BigInteger,
        val isCancel: Boolean = false
    ) : BaseSignRequest()
}

enum class BaseSignRefusal {
    INVALID_PRIVATE_KEY,
    INVALID_EXPECTED_FROM,
    SENDER_MISMATCH,
    INVALID_RECIPIENT,
    ZERO_ADDRESS_RECIPIENT,
    USDC_CONTRACT_RECIPIENT,
    INVALID_AMOUNT,
    INVALID_NONCE,
    INVALID_GAS_LIMIT,
    INVALID_FEE_PARAMETERS,
    FEES_TOO_HIGH,
    SIGNATURE_VERIFICATION_FAILED
}

sealed class BaseSignResult {
    data class Signed(
        val rawTx: ByteArray,
        val txHash: String,
        val unsignedTx: ByteArray,
        val signingHash: String,
        val from: String,
        val nonce: BigInteger,
        val totalFeeCeilingWei: BigInteger,
        val yParity: Int,
        val r: ByteArray,
        val s: ByteArray
    ) : BaseSignResult() {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Signed) return false
            return rawTx.contentEquals(other.rawTx) &&
                txHash == other.txHash &&
                unsignedTx.contentEquals(other.unsignedTx) &&
                signingHash == other.signingHash &&
                from == other.from &&
                nonce == other.nonce &&
                totalFeeCeilingWei == other.totalFeeCeilingWei &&
                yParity == other.yParity &&
                r.contentEquals(other.r) &&
                s.contentEquals(other.s)
        }

        override fun hashCode(): Int {
            var result = rawTx.contentHashCode()
            result = 31 * result + txHash.hashCode()
            result = 31 * result + unsignedTx.contentHashCode()
            result = 31 * result + signingHash.hashCode()
            result = 31 * result + from.hashCode()
            result = 31 * result + nonce.hashCode()
            result = 31 * result + totalFeeCeilingWei.hashCode()
            result = 31 * result + yParity
            result = 31 * result + r.contentHashCode()
            result = 31 * result + s.contentHashCode()
            return result
        }
    }

    data class Refused(val reason: BaseSignRefusal) : BaseSignResult()
}

object BaseSigner {
    private val SECP256K1_N = BigInteger(
        "FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEBAAEDCE6AF48A03BBFD25E8CD0364141",
        16
    )
    private val SECP256K1_HALF_N = SECP256K1_N.shiftRight(1)
    private val MAX_NONCE = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.valueOf(2L))
    private val USDC_CONTRACT_20: ByteArray = requireNotNull(Eip55.parse(BaseConstants.USDC_CONTRACT)) {
        "Invalid Base USDC contract constant"
    }
    private val HEX_LOWER = "0123456789abcdef".toCharArray()

    @Volatile
    internal var signCompactForTests: ((digest32: ByteArray, privateKey: ByteArray) -> ByteArray)? = null

    private class RecoverableSignature(
        val r: ByteArray,
        val s: ByteArray,
        val yParity: Int
    )

    fun sign(request: BaseSignRequest, privateKey: ByteArray): BaseSignResult {
        if (privateKey.size != 32 || !safeSecKeyVerify(privateKey)) {
            return BaseSignResult.Refused(BaseSignRefusal.INVALID_PRIVATE_KEY)
        }

        val expectedFrom20 = Eip55.parse(request.expectedFrom)
            ?: return BaseSignResult.Refused(BaseSignRefusal.INVALID_EXPECTED_FROM)
        if (Eip55.isZeroAddress(expectedFrom20)) {
            return BaseSignResult.Refused(BaseSignRefusal.INVALID_EXPECTED_FROM)
        }
        val expectedFromChecksummed = Eip55.checksum(expectedFrom20)

        val signerPubKey65 = try {
            NativeSecp256k1.pubkeyCreate(privateKey)
        } catch (_: Exception) {
            return BaseSignResult.Refused(BaseSignRefusal.INVALID_PRIVATE_KEY)
        }

        return try {
            if (signerPubKey65.size != 65 || signerPubKey65[0] != 0x04.toByte()) {
                return BaseSignResult.Refused(BaseSignRefusal.INVALID_PRIVATE_KEY)
            }
            val derivedFromChecksummed = BaseKeyDerivation.addressFromUncompressedPublicKey(signerPubKey65)
            if (derivedFromChecksummed != expectedFromChecksummed) {
                return BaseSignResult.Refused(BaseSignRefusal.SENDER_MISMATCH)
            }

            val recipient20 = Eip55.parse(request.recipient)
                ?: return BaseSignResult.Refused(BaseSignRefusal.INVALID_RECIPIENT)
            if (Eip55.isZeroAddress(recipient20)) {
                return BaseSignResult.Refused(BaseSignRefusal.ZERO_ADDRESS_RECIPIENT)
            }

            val txTo20: ByteArray
            val txValueWei: BigInteger
            val txData: ByteArray
            val minGasLimit: BigInteger
            val maxGasLimit: BigInteger

            when (request) {
                is BaseSignRequest.UsdcTransfer -> {
                    if (recipient20.contentEquals(USDC_CONTRACT_20)) {
                        return BaseSignResult.Refused(BaseSignRefusal.USDC_CONTRACT_RECIPIENT)
                    }
                    if (request.amountUnits <= BigInteger.ZERO || request.amountUnits > BaseConstants.MAX_UINT256) {
                        return BaseSignResult.Refused(BaseSignRefusal.INVALID_AMOUNT)
                    }
                    txTo20 = USDC_CONTRACT_20
                    txValueWei = BigInteger.ZERO
                    txData = Erc20.transferCalldata(recipient20, request.amountUnits)
                    minGasLimit = BaseConstants.USDC_TRANSFER_MIN_GAS_LIMIT
                    maxGasLimit = BaseConstants.USDC_TRANSFER_MAX_GAS_LIMIT
                }

                is BaseSignRequest.EthSend -> {
                    if (request.isCancel) {
                        if (!recipient20.contentEquals(expectedFrom20)) {
                            return BaseSignResult.Refused(BaseSignRefusal.INVALID_RECIPIENT)
                        }
                        if (request.valueWei != BigInteger.ZERO) {
                            return BaseSignResult.Refused(BaseSignRefusal.INVALID_AMOUNT)
                        }
                        txTo20 = recipient20
                        txValueWei = BigInteger.ZERO
                        txData = ByteArray(0)
                        minGasLimit = BaseConstants.ETH_SEND_MIN_GAS_LIMIT
                        maxGasLimit = BaseConstants.ETH_SEND_MIN_GAS_LIMIT
                    } else {
                        if (request.valueWei <= BigInteger.ZERO || request.valueWei > BaseConstants.MAX_UINT256) {
                            return BaseSignResult.Refused(BaseSignRefusal.INVALID_AMOUNT)
                        }
                        txTo20 = recipient20
                        txValueWei = request.valueWei
                        txData = ByteArray(0)
                        minGasLimit = BaseConstants.ETH_SEND_MIN_GAS_LIMIT
                        maxGasLimit = BaseConstants.ETH_SEND_MAX_GAS_LIMIT
                    }
                }
            }

            if (request.nonce < BigInteger.ZERO || request.nonce > MAX_NONCE) {
                return BaseSignResult.Refused(BaseSignRefusal.INVALID_NONCE)
            }
            if (request.gasLimit < minGasLimit || request.gasLimit > maxGasLimit) {
                return BaseSignResult.Refused(BaseSignRefusal.INVALID_GAS_LIMIT)
            }
            if (request.maxPriorityFeePerGas < BigInteger.ZERO ||
                request.maxFeePerGas <= BigInteger.ZERO ||
                request.maxPriorityFeePerGas > request.maxFeePerGas ||
                request.l1FeeCeilingWei < BigInteger.ZERO
            ) {
                return BaseSignResult.Refused(BaseSignRefusal.INVALID_FEE_PARAMETERS)
            }

            val totalFeeCeilingWei = request.gasLimit
                .multiply(request.maxFeePerGas)
                .add(request.l1FeeCeilingWei)
            if (totalFeeCeilingWei > BaseConstants.MAX_TOTAL_FEE_WEI) {
                return BaseSignResult.Refused(BaseSignRefusal.FEES_TOO_HIGH)
            }

            val unsignedTx = encodeUnsignedEip1559(
                chainId = BaseConstants.CHAIN_ID_BIG,
                nonce = request.nonce,
                maxPriorityFeePerGas = request.maxPriorityFeePerGas,
                maxFeePerGas = request.maxFeePerGas,
                gasLimit = request.gasLimit,
                to20 = txTo20,
                valueWei = txValueWei,
                data = txData
            )
            val signingHashBytes = Keccak.keccak256(unsignedTx)

            val sig = signDigestRecoverable(signingHashBytes, privateKey, signerPubKey65)
                ?: return BaseSignResult.Refused(BaseSignRefusal.SIGNATURE_VERIFICATION_FAILED)

            val rawTx = encodeSignedEip1559(
                chainId = BaseConstants.CHAIN_ID_BIG,
                nonce = request.nonce,
                maxPriorityFeePerGas = request.maxPriorityFeePerGas,
                maxFeePerGas = request.maxFeePerGas,
                gasLimit = request.gasLimit,
                to20 = txTo20,
                valueWei = txValueWei,
                data = txData,
                yParity = sig.yParity,
                r32 = sig.r,
                s32 = sig.s
            )

            val recoveredFrom = recoverAddressFromDigest(signingHashBytes, sig.r, sig.s, sig.yParity)
            if (recoveredFrom != expectedFromChecksummed) {
                return BaseSignResult.Refused(BaseSignRefusal.SIGNATURE_VERIFICATION_FAILED)
            }

            val txHashBytes = Keccak.keccak256(rawTx)
            BaseSignResult.Signed(
                rawTx = rawTx,
                txHash = "0x${toHexLower(txHashBytes)}",
                unsignedTx = unsignedTx,
                signingHash = "0x${toHexLower(signingHashBytes)}",
                from = expectedFromChecksummed,
                nonce = request.nonce,
                totalFeeCeilingWei = totalFeeCeilingWei,
                yParity = sig.yParity,
                r = sig.r.copyOf(),
                s = sig.s.copyOf()
            )
        } finally {
            signerPubKey65.fill(0)
        }
    }

    fun personalSign(message: String, privateKey: ByteArray): ByteArray {
        require(privateKey.size == 32 && safeSecKeyVerify(privateKey)) {
            "Invalid secp256k1 private key"
        }
        val pubKey65 = NativeSecp256k1.pubkeyCreate(privateKey)
        return try {
            require(pubKey65.size == 65 && pubKey65[0] == 0x04.toByte()) {
                "Unexpected secp256k1 public key encoding"
            }
            val expectedAddress = BaseKeyDerivation.addressFromUncompressedPublicKey(pubKey65)
            val digest = eip191Digest(message)
            val sig = signDigestRecoverable(digest, privateKey, pubKey65)
                ?: error("Failed to produce verifiable EIP-191 signature")
            val sig65 = ByteArray(65)
            sig.r.copyInto(sig65, 0)
            sig.s.copyInto(sig65, 32)
            sig65[64] = (27 + sig.yParity).toByte()
            check(recoverPersonalSigner(message, sig65) == expectedAddress) {
                "EIP-191 signature failed post-sign recovery"
            }
            sig65
        } finally {
            pubKey65.fill(0)
        }
    }

    fun recoverPersonalSigner(message: String, sig65: ByteArray): String? {
        if (sig65.size != 65) return null
        val v = sig65[64].toInt() and 0xff
        if (v != 27 && v != 28) return null
        val yParity = v - 27
        val r = sig65.copyOfRange(0, 32)
        val s = sig65.copyOfRange(32, 64)
        val digest = eip191Digest(message)
        return recoverAddressFromDigest(digest, r, s, yParity)
    }

    internal fun eip191Digest(message: String): ByteArray {
        val msgBytes = message.toByteArray(Charsets.UTF_8)
        val prefix = "\u0019Ethereum Signed Message:\n${msgBytes.size}".toByteArray(Charsets.US_ASCII)
        val payload = ByteArray(prefix.size + msgBytes.size)
        prefix.copyInto(payload, 0)
        msgBytes.copyInto(payload, prefix.size)
        return Keccak.keccak256(payload)
    }

    internal fun encodeUnsignedEip1559(
        chainId: BigInteger,
        nonce: BigInteger,
        maxPriorityFeePerGas: BigInteger,
        maxFeePerGas: BigInteger,
        gasLimit: BigInteger,
        to20: ByteArray,
        valueWei: BigInteger,
        data: ByteArray
    ): ByteArray {
        require(to20.size == Eip55.ADDRESS_BYTES) { "Expected ${Eip55.ADDRESS_BYTES}-byte to address" }
        val body = Rlp.encodeList(
            Rlp.encodeBigInteger(chainId),
            Rlp.encodeBigInteger(nonce),
            Rlp.encodeBigInteger(maxPriorityFeePerGas),
            Rlp.encodeBigInteger(maxFeePerGas),
            Rlp.encodeBigInteger(gasLimit),
            Rlp.encodeBytes(to20),
            Rlp.encodeBigInteger(valueWei),
            Rlp.encodeBytes(data),
            Rlp.encodeList()
        )
        return ByteArray(1 + body.size).also {
            it[0] = BaseConstants.EIP1559_TX_TYPE
            body.copyInto(it, 1)
        }
    }

    internal fun encodeSignedEip1559(
        chainId: BigInteger,
        nonce: BigInteger,
        maxPriorityFeePerGas: BigInteger,
        maxFeePerGas: BigInteger,
        gasLimit: BigInteger,
        to20: ByteArray,
        valueWei: BigInteger,
        data: ByteArray,
        yParity: Int,
        r32: ByteArray,
        s32: ByteArray
    ): ByteArray {
        require(to20.size == Eip55.ADDRESS_BYTES) { "Expected ${Eip55.ADDRESS_BYTES}-byte to address" }
        require(yParity == 0 || yParity == 1) { "yParity must be 0 or 1" }
        require(r32.size == 32 && s32.size == 32) { "r and s must be 32 bytes" }
        val body = Rlp.encodeList(
            Rlp.encodeBigInteger(chainId),
            Rlp.encodeBigInteger(nonce),
            Rlp.encodeBigInteger(maxPriorityFeePerGas),
            Rlp.encodeBigInteger(maxFeePerGas),
            Rlp.encodeBigInteger(gasLimit),
            Rlp.encodeBytes(to20),
            Rlp.encodeBigInteger(valueWei),
            Rlp.encodeBytes(data),
            Rlp.encodeList(),
            Rlp.encodeInt(yParity),
            Rlp.encodeBigInteger(BigInteger(1, r32)),
            Rlp.encodeBigInteger(BigInteger(1, s32))
        )
        return ByteArray(1 + body.size).also {
            it[0] = BaseConstants.EIP1559_TX_TYPE
            body.copyInto(it, 1)
        }
    }

    internal fun recoverAddressFromDigest(
        digest32: ByteArray,
        r32: ByteArray,
        s32: ByteArray,
        yParity: Int
    ): String? {
        if (digest32.size != 32 || r32.size != 32 || s32.size != 32) return null
        if (yParity != 0 && yParity != 1) return null

        val r = BigInteger(1, r32)
        val s = BigInteger(1, s32)
        if (r < BigInteger.ONE || r >= SECP256K1_N) return null
        if (s < BigInteger.ONE || s > SECP256K1_HALF_N) return null

        val sig64 = ByteArray(64)
        r32.copyInto(sig64, 0)
        s32.copyInto(sig64, 32)

        val recoveredPub = try {
            NativeSecp256k1.ecdsaRecover(sig64, digest32, yParity)
        } catch (_: Exception) {
            return null
        }
        return try {
            if (recoveredPub.size != 65 || recoveredPub[0] != 0x04.toByte()) {
                null
            } else {
                BaseKeyDerivation.addressFromUncompressedPublicKey(recoveredPub)
            }
        } finally {
            recoveredPub.fill(0)
        }
    }

    private fun signDigestRecoverable(
        digest32: ByteArray,
        privateKey: ByteArray,
        expectedPubKey65: ByteArray
    ): RecoverableSignature? {
        if (digest32.size != 32 || privateKey.size != 32 || expectedPubKey65.size != 65) return null
        val rawSig = try {
            signCompactForTests?.invoke(digest32, privateKey)
                ?: NativeSecp256k1.sign(digest32, privateKey)
        } catch (_: Exception) {
            return null
        }
        if (rawSig.size != 64) return null

        val rBytes = rawSig.copyOfRange(0, 32)
        val sBytesRaw = rawSig.copyOfRange(32, 64)
        val r = BigInteger(1, rBytes)
        val sRaw = BigInteger(1, sBytesRaw)
        if (r < BigInteger.ONE || r >= SECP256K1_N) return null
        if (sRaw < BigInteger.ONE || sRaw >= SECP256K1_N) return null

        val s = if (sRaw > SECP256K1_HALF_N) SECP256K1_N.subtract(sRaw) else sRaw
        val sBytes = bigIntToFixed32(s)
        val sig64 = ByteArray(64)
        rBytes.copyInto(sig64, 0)
        sBytes.copyInto(sig64, 32)

        var matchedParity = -1
        for (recid in 0..1) {
            val recovered = try {
                NativeSecp256k1.ecdsaRecover(sig64, digest32, recid)
            } catch (_: Exception) {
                null
            }
            if (recovered != null) {
                val matches = recovered.contentEquals(expectedPubKey65)
                recovered.fill(0)
                if (matches) {
                    matchedParity = recid
                    break
                }
            }
        }
        if (matchedParity !in 0..1) return null
        return RecoverableSignature(r = rBytes, s = sBytes, yParity = matchedParity)
    }

    private fun safeSecKeyVerify(privateKey: ByteArray): Boolean = try {
        NativeSecp256k1.secKeyVerify(privateKey)
    } catch (_: Exception) {
        false
    }

    private fun bigIntToFixed32(value: BigInteger): ByteArray {
        val raw = value.toByteArray()
        val srcOffset = if (raw.size > 1 && raw[0] == 0.toByte()) 1 else 0
        val len = raw.size - srcOffset
        require(len in 1..32) { "Scalar does not fit in 32 bytes: $len" }
        val out = ByteArray(32)
        System.arraycopy(raw, srcOffset, out, 32 - len, len)
        return out
    }

    private fun toHexLower(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xff
            out[i * 2] = HEX_LOWER[v ushr 4]
            out[i * 2 + 1] = HEX_LOWER[v and 0x0f]
        }
        return String(out)
    }
}
