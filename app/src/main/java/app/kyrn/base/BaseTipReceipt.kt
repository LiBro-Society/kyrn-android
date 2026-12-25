package app.kyrn.base

import app.kyrn.nostr.NostrKeyCrypto
import app.kyrn.nostr.NostrEvent
import app.kyrn.nostr.NostrKind
import app.kyrn.wallet.AssetAmount
import app.kyrn.wallet.AssetId
import java.math.BigInteger
import java.util.Locale

data class BaseTipReceiptPayload(
    val recipientPubkey: String,
    val postId: String?,
    val asset: AssetId,
    val chainId: Long,
    val txId: String,
    val baseAddress: String,
    val amountUnits: BigInteger,
    val evmFrom: String,
    val evmSig: String
) {
    val amount: AssetAmount
        get() = AssetAmount(asset, amountUnits)

    val hasEvmProof: Boolean
        get() = evmFrom.isNotEmpty() && evmSig.isNotEmpty()
}

object BaseTipReceipt {
    const val TAG_RECIPIENT: String = "p"
    const val TAG_POST: String = "e"
    const val TAG_ASSET: String = "asset"
    const val TAG_CHAIN_ID: String = "chain_id"
    const val TAG_TXID: String = "txid"
    const val TAG_BASE_ADDR: String = "base_addr"
    const val TAG_AMOUNT_UNITS: String = "amount_units"
    const val TAG_EVM_FROM: String = "evm_from"
    const val TAG_EVM_SIG: String = "evm_sig"

    const val TIP_SIG_PREFIX: String = "kyrn-tip-v1"
    const val EVM_SIG_BYTES: Int = 65
    private const val EVM_SIG_HEX_LENGTH: Int = 2 + EVM_SIG_BYTES * 2
    private const val MAX_UINT256_DECIMAL_DIGITS: Int = 78

    private val HEX64_LOWER = Regex("^[0-9a-f]{64}$")
    private val STRUCTURED_TAGS = setOf(
        TAG_RECIPIENT,
        TAG_POST,
        TAG_ASSET,
        TAG_CHAIN_ID,
        TAG_TXID,
        TAG_BASE_ADDR,
        TAG_AMOUNT_UNITS,
        TAG_EVM_FROM,
        TAG_EVM_SIG
    )

    internal sealed class ParseResult {
        data class Ok(val payload: BaseTipReceiptPayload) : ParseResult()
        data class Invalid(val reason: String) : ParseResult()
    }

    fun payerProofMessage(
        asset: AssetId,
        txId: String,
        senderNostrPubkey: String,
        recipientPubkey: String,
        amountUnits: BigInteger
    ): String {
        requireBaseAsset(asset)
        val cleanTxId = BaseRpcClient.parseStrictHash32(txId)
            ?: throw IllegalArgumentException("Invalid txid")
        val cleanSender = requireHex64Lower(senderNostrPubkey, "senderNostrPubkey")
        val cleanRecipient = requireHex64Lower(recipientPubkey, "recipientPubkey")
        requirePositiveUint256(amountUnits)
        return "$TIP_SIG_PREFIX:${asset.wireId}:$cleanTxId:$cleanSender:$cleanRecipient:$amountUnits"
    }

    fun signPayerProof(
        asset: AssetId,
        txId: String,
        senderNostrPubkey: String,
        recipientPubkey: String,
        amountUnits: BigInteger,
        basePrivateKey: ByteArray
    ): String {
        val message = payerProofMessage(
            asset = asset,
            txId = txId,
            senderNostrPubkey = senderNostrPubkey,
            recipientPubkey = recipientPubkey,
            amountUnits = amountUnits
        )
        val sig65 = BaseSigner.personalSign(message, basePrivateKey)
        return BaseRpcClient.encodeHexData(sig65)
    }

    fun verifyPayerProof(
        asset: AssetId,
        txId: String,
        senderNostrPubkey: String,
        recipientPubkey: String,
        amountUnits: BigInteger,
        evmFrom: String,
        evmSig: String
    ): Boolean {
        if (asset != AssetId.USDC_BASE && asset != AssetId.ETH_BASE) return false
        val cleanTxId = BaseRpcClient.parseStrictHash32(txId) ?: return false
        val cleanSender = senderNostrPubkey.lowercase(Locale.ROOT)
        val cleanRecipient = recipientPubkey.lowercase(Locale.ROOT)
        if (!HEX64_LOWER.matches(cleanSender) || !HEX64_LOWER.matches(cleanRecipient)) return false
        if (amountUnits <= BigInteger.ZERO || amountUnits > BaseConstants.MAX_UINT256) return false

        val expectedFrom20 = Eip55.parse(evmFrom)?.takeUnless(Eip55::isZeroAddress) ?: return false
        val sig65 = decodeStrictSig65(evmSig) ?: return false

        val message = "$TIP_SIG_PREFIX:${asset.wireId}:$cleanTxId:$cleanSender:$cleanRecipient:$amountUnits"
        val recovered = BaseSigner.recoverPersonalSigner(message, sig65) ?: return false
        val recovered20 = Eip55.parse(recovered) ?: return false
        return recovered20.contentEquals(expectedFrom20)
    }

    fun buildEvent(
        recipientPubkey: String,
        postId: String? = null,
        asset: AssetId,
        txId: String,
        baseAddress: String,
        amountUnits: BigInteger,
        note: String = "",
        senderNostrPubkeyHex: String,
        senderNostrPrivateKeyHex: String,
        basePrivateKey: ByteArray,
        createdAt: Int = (System.currentTimeMillis() / 1000L).toInt()
    ): NostrEvent {
        val cleanSender = requireHex64Lower(senderNostrPubkeyHex, "senderNostrPubkeyHex")
        val cleanRecipient = requireHex64Lower(recipientPubkey, "recipientPubkey")
        val cleanTxId = BaseRpcClient.parseStrictHash32(txId)
            ?: throw IllegalArgumentException("Invalid txid")
        val evmFrom = BaseKeyDerivation.addressFromPrivateKey(basePrivateKey)
        val evmSig = signPayerProof(
            asset = asset,
            txId = cleanTxId,
            senderNostrPubkey = cleanSender,
            recipientPubkey = cleanRecipient,
            amountUnits = amountUnits,
            basePrivateKey = basePrivateKey
        )
        return buildEventWithProof(
            recipientPubkey = cleanRecipient,
            postId = postId,
            asset = asset,
            txId = cleanTxId,
            baseAddress = baseAddress,
            amountUnits = amountUnits,
            evmFrom = evmFrom,
            evmSig = evmSig,
            note = note,
            senderNostrPubkeyHex = cleanSender,
            senderNostrPrivateKeyHex = senderNostrPrivateKeyHex,
            createdAt = createdAt
        )
    }

    fun buildEventWithEntropy(
        recipientPubkey: String,
        postId: String? = null,
        asset: AssetId,
        txId: String,
        baseAddress: String,
        amountUnits: BigInteger,
        note: String = "",
        senderNostrPubkeyHex: String,
        senderNostrPrivateKeyHex: String,
        walletEntropy: ByteArray,
        createdAt: Int = (System.currentTimeMillis() / 1000L).toInt()
    ): NostrEvent? = BaseKeyDerivation.useBaseSigningKey(walletEntropy) { basePriv, _ ->
        buildEvent(
            recipientPubkey = recipientPubkey,
            postId = postId,
            asset = asset,
            txId = txId,
            baseAddress = baseAddress,
            amountUnits = amountUnits,
            note = note,
            senderNostrPubkeyHex = senderNostrPubkeyHex,
            senderNostrPrivateKeyHex = senderNostrPrivateKeyHex,
            basePrivateKey = basePriv,
            createdAt = createdAt
        )
    }

    fun buildEventWithProof(
        recipientPubkey: String,
        postId: String? = null,
        asset: AssetId,
        txId: String,
        baseAddress: String,
        amountUnits: BigInteger,
        evmFrom: String,
        evmSig: String,
        note: String = "",
        senderNostrPubkeyHex: String,
        senderNostrPrivateKeyHex: String,
        createdAt: Int = (System.currentTimeMillis() / 1000L).toInt()
    ): NostrEvent {
        require(createdAt > 0) { "createdAt must be positive" }
        val cleanSender = requireHex64Lower(senderNostrPubkeyHex, "senderNostrPubkeyHex")
        require(NostrKeyCrypto.isValidPublicKey(cleanSender)) { "Invalid sender Nostr pubkey" }
        val cleanRecipient = requireHex64Lower(recipientPubkey, "recipientPubkey")
        val cleanPostId = postId?.let { requireHex64Lower(it, "postId") }
        requireBaseAsset(asset)
        val cleanTxId = BaseRpcClient.parseStrictHash32(txId)
            ?: throw IllegalArgumentException("Invalid txid")
        val checksumRecipientAddr = Eip55.parse(baseAddress)
            ?.takeUnless(Eip55::isZeroAddress)
            ?.let(Eip55::checksum)
            ?: throw IllegalArgumentException("Invalid base_addr")
        requirePositiveUint256(amountUnits)

        val checksumFrom = Eip55.parse(evmFrom)
            ?.takeUnless(Eip55::isZeroAddress)
            ?.let(Eip55::checksum)
            ?: throw IllegalArgumentException("Invalid evm_from")
        val cleanSig = normalizeStrictSig65Hex(evmSig)
            ?: throw IllegalArgumentException("Invalid evm_sig")
        require(
            verifyPayerProof(
                asset = asset,
                txId = cleanTxId,
                senderNostrPubkey = cleanSender,
                recipientPubkey = cleanRecipient,
                amountUnits = amountUnits,
                evmFrom = checksumFrom,
                evmSig = cleanSig
            )
        ) { "evm_sig does not recover to evm_from" }

        val tags = buildTags(
            recipientPubkey = cleanRecipient,
            postId = cleanPostId,
            asset = asset,
            txId = cleanTxId,
            baseAddress = checksumRecipientAddr,
            amountUnits = amountUnits,
            evmFrom = checksumFrom,
            evmSig = cleanSig
        )
        val signed = NostrEvent(
            pubkey = cleanSender,
            createdAt = createdAt,
            kind = NostrKind.BASE_TIP_RECEIPT,
            tags = tags,
            content = note
        ).sign(senderNostrPrivateKeyHex)
        check(signed.isValidSignature()) { "Signed kind 9737 event failed self-verification" }
        check(parse(signed) != null) { "Signed kind 9737 event failed tag self-verification" }
        return signed
    }

    fun buildTags(
        recipientPubkey: String,
        postId: String? = null,
        asset: AssetId,
        txId: String,
        baseAddress: String,
        amountUnits: BigInteger,
        evmFrom: String,
        evmSig: String
    ): List<List<String>> {
        val cleanRecipient = requireHex64Lower(recipientPubkey, "recipientPubkey")
        val cleanPostId = postId?.let { requireHex64Lower(it, "postId") }
        requireBaseAsset(asset)
        val cleanTxId = BaseRpcClient.parseStrictHash32(txId)
            ?: throw IllegalArgumentException("Invalid txid")
        val checksumRecipientAddr = Eip55.parse(baseAddress)
            ?.takeUnless(Eip55::isZeroAddress)
            ?.let(Eip55::checksum)
            ?: throw IllegalArgumentException("Invalid base_addr")
        requirePositiveUint256(amountUnits)
        val checksumFrom = Eip55.parse(evmFrom)
            ?.takeUnless(Eip55::isZeroAddress)
            ?.let(Eip55::checksum)
            ?: throw IllegalArgumentException("Invalid evm_from")
        val cleanSig = normalizeStrictSig65Hex(evmSig)
            ?: throw IllegalArgumentException("Invalid evm_sig")

        return buildList {
            add(listOf(TAG_RECIPIENT, cleanRecipient))
            if (cleanPostId != null) add(listOf(TAG_POST, cleanPostId))
            add(listOf(TAG_ASSET, asset.wireId))
            add(listOf(TAG_CHAIN_ID, BaseConstants.CHAIN_ID.toString()))
            add(listOf(TAG_TXID, cleanTxId))
            add(listOf(TAG_BASE_ADDR, checksumRecipientAddr))
            add(listOf(TAG_AMOUNT_UNITS, amountUnits.toString()))
            add(listOf(TAG_EVM_FROM, checksumFrom))
            add(listOf(TAG_EVM_SIG, cleanSig))
        }
    }

    fun parse(event: NostrEvent): BaseTipReceiptPayload? {
        if (event.kind != NostrKind.BASE_TIP_RECEIPT) return null
        return parseTags(event.tags)
    }

    fun parseTags(tags: List<List<String>>): BaseTipReceiptPayload? =
        (parseTagsDetailed(tags) as? ParseResult.Ok)?.payload

    internal fun parseTagsDetailed(tags: List<List<String>>): ParseResult {
        val seen = HashMap<String, String>(STRUCTURED_TAGS.size)
        for (tag in tags) {
            if (tag.isEmpty()) continue
            val name = tag[0]
            if (name.startsWith("kaspa_")) {
                return ParseResult.Invalid("Unexpected Kaspa tag '$name' on Base tip receipt")
            }
            if (name !in STRUCTURED_TAGS) continue
            if (tag.size < 2) {
                return ParseResult.Invalid("Malformed '$name' tag missing value")
            }
            if (seen.put(name, tag[1]) != null) {
                return ParseResult.Invalid("Duplicate '$name' tag")
            }
        }

        val chainIdRaw = seen[TAG_CHAIN_ID]
            ?: return ParseResult.Invalid("Missing chain_id")
        if (chainIdRaw != BaseConstants.CHAIN_ID.toString()) {
            return ParseResult.Invalid("Wrong chain_id: $chainIdRaw")
        }

        val recipientPubkey = seen[TAG_RECIPIENT]
            ?.takeIf { HEX64_LOWER.matches(it) }
            ?: return ParseResult.Invalid("Missing or malformed recipient pubkey")

        val postIdRaw = seen[TAG_POST]
        val postId = if (postIdRaw == null) {
            null
        } else {
            postIdRaw.takeIf { HEX64_LOWER.matches(it) }
                ?: return ParseResult.Invalid("Malformed post id")
        }

        val assetRaw = seen[TAG_ASSET]
            ?: return ParseResult.Invalid("Missing asset")
        val asset = AssetId.fromWireId(assetRaw)
            ?.takeIf { it == AssetId.USDC_BASE || it == AssetId.ETH_BASE }
            ?: return ParseResult.Invalid("Unsupported asset: $assetRaw")

        val txId = seen[TAG_TXID]?.let(BaseRpcClient::parseStrictHash32)
            ?: return ParseResult.Invalid("Missing or malformed txid")

        val baseAddr = seen[TAG_BASE_ADDR]
            ?.let(Eip55::parse)
            ?.takeUnless(Eip55::isZeroAddress)
            ?.let(Eip55::checksum)
            ?: return ParseResult.Invalid("Missing or invalid base_addr")

        val amountUnits = seen[TAG_AMOUNT_UNITS]?.let(::parseStrictPositiveUint256)
            ?: return ParseResult.Invalid("Missing or invalid amount_units")

        val evmFromRaw = seen[TAG_EVM_FROM]
            ?: return ParseResult.Invalid("Missing evm_from")
        val evmFrom = Eip55.parse(evmFromRaw)
            ?.takeUnless(Eip55::isZeroAddress)
            ?.let(Eip55::checksum)
            ?: return ParseResult.Invalid("Malformed evm_from")

        val evmSigRaw = seen[TAG_EVM_SIG]
            ?: return ParseResult.Invalid("Missing evm_sig")
        val evmSig = normalizeStrictSig65Hex(evmSigRaw)
            ?: return ParseResult.Invalid("Malformed evm_sig")

        return ParseResult.Ok(
            BaseTipReceiptPayload(
                recipientPubkey = recipientPubkey,
                postId = postId,
                asset = asset,
                chainId = BaseConstants.CHAIN_ID,
                txId = txId,
                baseAddress = baseAddr,
                amountUnits = amountUnits,
                evmFrom = evmFrom,
                evmSig = evmSig
            )
        )
    }

    internal fun parseStrictPositiveUint256(raw: String): BigInteger? {
        if (raw.isEmpty() || raw.length > MAX_UINT256_DECIMAL_DIGITS) return null
        if (raw[0] !in '1'..'9') return null
        for (i in 1 until raw.length) {
            if (raw[i] !in '0'..'9') return null
        }
        val parsed = BigInteger(raw)
        if (parsed <= BigInteger.ZERO || parsed > BaseConstants.MAX_UINT256) return null
        return parsed
    }

    internal fun normalizeStrictSig65Hex(raw: String): String? {
        if (raw.length != EVM_SIG_HEX_LENGTH || raw[0] != '0' || raw[1] != 'x') return null
        for (i in 2 until EVM_SIG_HEX_LENGTH) {
            val c = raw[i]
            if (c !in '0'..'9' && c !in 'a'..'f' && c !in 'A'..'F') return null
        }
        return raw.lowercase(Locale.ROOT)
    }

    internal fun decodeStrictSig65(raw: String): ByteArray? {
        val clean = normalizeStrictSig65Hex(raw) ?: return null
        val out = ByteArray(EVM_SIG_BYTES)
        for (i in 0 until EVM_SIG_BYTES) {
            val hi = hexNibble(clean[2 + i * 2])
            val lo = hexNibble(clean[2 + i * 2 + 1])
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    private fun requireBaseAsset(asset: AssetId) {
        require(asset == AssetId.USDC_BASE || asset == AssetId.ETH_BASE) {
            "Base tip receipts support only usdc_base and eth_base, got ${asset.wireId}"
        }
    }

    private fun requireHex64Lower(value: String, name: String): String {
        val lower = value.lowercase(Locale.ROOT)
        require(HEX64_LOWER.matches(lower)) { "Invalid $name" }
        return lower
    }

    private fun requirePositiveUint256(amountUnits: BigInteger) {
        require(amountUnits > BigInteger.ZERO && amountUnits <= BaseConstants.MAX_UINT256) {
            "amount_units must be in 1..MAX_UINT256"
        }
    }

    private fun hexNibble(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        else -> error("Invalid hex character")
    }
}
