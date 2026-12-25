package app.kyrn.base

import app.kyrn.feed.FeedAccount
import app.kyrn.kaspa.TipVerificationRateLimiter
import app.kyrn.nostr.NostrKind
import app.kyrn.wallet.AssetAmount
import app.kyrn.wallet.AssetId
import java.math.BigInteger
import java.util.Locale

data class BaseChatPaymentTagPayload(
    val txId: String,
    val asset: AssetId,
    val amountUnits: BigInteger,
    val baseAddress: String,
    val evmFrom: String,
    val evmSig: String,
    val chainId: Long = BaseConstants.CHAIN_ID,
    val isTipNotice: Boolean = false
) {
    val amount: AssetAmount
        get() = AssetAmount(asset, amountUnits)
}

sealed class BaseChatPaymentCheckResult {
    data class Verified(
        val asset: AssetId,
        val verifiedAmountUnits: BigInteger
    ) : BaseChatPaymentCheckResult() {
        val verifiedAmount: AssetAmount
            get() = AssetAmount(asset, verifiedAmountUnits)
    }

    data class Refuted(val reason: String) : BaseChatPaymentCheckResult()
    data object NotFound : BaseChatPaymentCheckResult()
    data class Unresolved(val reason: String) : BaseChatPaymentCheckResult()
}

object BaseChatPaymentProtocol {
    const val TAG_TXID: String = "base_txid"
    const val TAG_ASSET: String = "asset"
    const val TAG_AMOUNT_UNITS: String = "amount_units"
    const val TAG_BASE_ADDR: String = "base_addr"
    const val TAG_CHAIN_ID: String = "chain_id"
    const val TAG_EVM_FROM: String = "evm_from"
    const val TAG_EVM_SIG: String = "evm_sig"
    const val TAG_TIP_NOTICE: String = "base_tip_notice"

    const val CHAT_PAY_SIG_PREFIX: String = "kyrn-chat-pay-v1"
    const val ALREADY_CREDITED_REASON: String = "Transaction already credited"
    const val WALLET_WIPED_REASON: String = "Wallet wiped"

    private val HEX64_LOWER = Regex("^[0-9a-f]{64}$")
    private val STRUCTURED_TAGS = setOf(
        TAG_TXID,
        TAG_ASSET,
        TAG_AMOUNT_UNITS,
        TAG_BASE_ADDR,
        TAG_CHAIN_ID,
        TAG_EVM_FROM,
        TAG_EVM_SIG,
        TAG_TIP_NOTICE
    )

    fun readableContent(amount: AssetAmount): String {
        requireBaseAsset(amount.asset)
        requirePositiveUint256(amount.units)
        val plain = when (amount.asset) {
            AssetId.USDC_BASE -> amount.toPlainDecimal(minFractionDigits = 2)
            AssetId.ETH_BASE -> amount.toPlainDecimal(minFractionDigits = 0)
            AssetId.KAS -> error("Unsupported Base chat payment asset")
        }
        return "Sent $plain ${amount.asset.symbol}"
    }

    fun readableContent(asset: AssetId, amountUnits: BigInteger): String =
        readableContent(AssetAmount(asset, amountUnits))

    fun payerProofMessage(
        asset: AssetId,
        txId: String,
        senderNostrPubkey: String,
        recipientPubkey: String,
        amountUnits: BigInteger
    ): String {
        requireBaseAsset(asset)
        val cleanTxId = BaseRpcClient.parseStrictHash32(txId)
            ?: throw IllegalArgumentException("Invalid base_txid")
        val cleanSender = requireHex64Lower(senderNostrPubkey, "senderNostrPubkey")
        val cleanRecipient = requireHex64Lower(recipientPubkey, "recipientPubkey")
        requirePositiveUint256(amountUnits)
        return "$CHAT_PAY_SIG_PREFIX:${asset.wireId}:$cleanTxId:$cleanSender:$cleanRecipient:$amountUnits"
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
        val sig65 = BaseTipReceipt.decodeStrictSig65(evmSig) ?: return false

        val message = "$CHAT_PAY_SIG_PREFIX:${asset.wireId}:$cleanTxId:$cleanSender:$cleanRecipient:$amountUnits"
        val recovered = BaseSigner.recoverPersonalSigner(message, sig65) ?: return false
        val recovered20 = Eip55.parse(recovered) ?: return false
        return recovered20.contentEquals(expectedFrom20)
    }

    fun buildExtraTagsWithEntropy(
        txId: String,
        asset: AssetId,
        amountUnits: BigInteger,
        baseAddress: String,
        senderNostrPubkey: String,
        recipientPubkey: String,
        walletEntropy: ByteArray,
        isTipNotice: Boolean = false
    ): List<List<String>>? = BaseKeyDerivation.useBaseSigningKey(walletEntropy) { basePriv, _ ->
        buildExtraTags(
            txId = txId,
            asset = asset,
            amountUnits = amountUnits,
            baseAddress = baseAddress,
            senderNostrPubkey = senderNostrPubkey,
            recipientPubkey = recipientPubkey,
            basePrivateKey = basePriv,
            isTipNotice = isTipNotice
        )
    }

    fun buildExtraTagsWithEntropy(
        txId: String,
        amount: AssetAmount,
        baseAddress: String,
        senderNostrPubkey: String,
        recipientPubkey: String,
        walletEntropy: ByteArray,
        isTipNotice: Boolean = false
    ): List<List<String>>? = buildExtraTagsWithEntropy(
        txId = txId,
        asset = amount.asset,
        amountUnits = amount.units,
        baseAddress = baseAddress,
        senderNostrPubkey = senderNostrPubkey,
        recipientPubkey = recipientPubkey,
        walletEntropy = walletEntropy,
        isTipNotice = isTipNotice
    )

    fun buildExtraTags(
        txId: String,
        asset: AssetId,
        amountUnits: BigInteger,
        baseAddress: String,
        senderNostrPubkey: String,
        recipientPubkey: String,
        basePrivateKey: ByteArray,
        isTipNotice: Boolean = false
    ): List<List<String>> {
        val cleanTxId = BaseRpcClient.parseStrictHash32(txId)
            ?: throw IllegalArgumentException("Invalid base_txid")
        val cleanSender = requireHex64Lower(senderNostrPubkey, "senderNostrPubkey")
        val cleanRecipient = requireHex64Lower(recipientPubkey, "recipientPubkey")
        val evmFrom = BaseKeyDerivation.addressFromPrivateKey(basePrivateKey)
        val evmSig = signPayerProof(
            asset = asset,
            txId = cleanTxId,
            senderNostrPubkey = cleanSender,
            recipientPubkey = cleanRecipient,
            amountUnits = amountUnits,
            basePrivateKey = basePrivateKey
        )
        return buildExtraTagsWithProof(
            txId = cleanTxId,
            asset = asset,
            amountUnits = amountUnits,
            baseAddress = baseAddress,
            senderNostrPubkey = cleanSender,
            recipientPubkey = cleanRecipient,
            evmFrom = evmFrom,
            evmSig = evmSig,
            isTipNotice = isTipNotice
        )
    }

    fun buildExtraTags(
        txId: String,
        amount: AssetAmount,
        baseAddress: String,
        senderNostrPubkey: String,
        recipientPubkey: String,
        basePrivateKey: ByteArray,
        isTipNotice: Boolean = false
    ): List<List<String>> = buildExtraTags(
        txId = txId,
        asset = amount.asset,
        amountUnits = amount.units,
        baseAddress = baseAddress,
        senderNostrPubkey = senderNostrPubkey,
        recipientPubkey = recipientPubkey,
        basePrivateKey = basePrivateKey,
        isTipNotice = isTipNotice
    )

    fun buildExtraTagsWithProof(
        txId: String,
        asset: AssetId,
        amountUnits: BigInteger,
        baseAddress: String,
        senderNostrPubkey: String,
        recipientPubkey: String,
        evmFrom: String,
        evmSig: String,
        isTipNotice: Boolean = false
    ): List<List<String>> {
        val cleanTxId = BaseRpcClient.parseStrictHash32(txId)
            ?: throw IllegalArgumentException("Invalid base_txid")
        requireBaseAsset(asset)
        requirePositiveUint256(amountUnits)
        val cleanSender = requireHex64Lower(senderNostrPubkey, "senderNostrPubkey")
        val cleanRecipient = requireHex64Lower(recipientPubkey, "recipientPubkey")
        val checksumAddr = Eip55.parse(baseAddress)
            ?.takeUnless(Eip55::isZeroAddress)
            ?.let(Eip55::checksum)
            ?: throw IllegalArgumentException("Invalid base_addr")
        val checksumFrom = Eip55.parse(evmFrom)
            ?.takeUnless(Eip55::isZeroAddress)
            ?.let(Eip55::checksum)
            ?: throw IllegalArgumentException("Invalid evm_from")
        val cleanSig = BaseTipReceipt.normalizeStrictSig65Hex(evmSig)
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

        return buildList {
            add(listOf(TAG_TXID, cleanTxId))
            add(listOf(TAG_ASSET, asset.wireId))
            add(listOf(TAG_AMOUNT_UNITS, amountUnits.toString()))
            add(listOf(TAG_BASE_ADDR, checksumAddr))
            add(listOf(TAG_CHAIN_ID, BaseConstants.CHAIN_ID.toString()))
            add(listOf(TAG_EVM_FROM, checksumFrom))
            add(listOf(TAG_EVM_SIG, cleanSig))
            if (isTipNotice) {
                add(listOf(TAG_TIP_NOTICE, "1"))
            }
        }
    }

    fun isEligibleAccountPaymentRumor(
        geohash: String,
        rumorKind: Int,
        rumorTags: List<List<String>>,
        identityPubkeyHex: String,
        activeAccountPubkeyHex: String?
    ): Boolean {
        if (geohash.isNotEmpty()) return false
        if (rumorKind != NostrKind.DIRECT_MESSAGE) return false
        val cleanIdentity = identityPubkeyHex.trim().lowercase(Locale.ROOT)
        val cleanActive = activeAccountPubkeyHex?.trim()?.lowercase(Locale.ROOT)
        if (cleanActive.isNullOrEmpty() || !HEX64_LOWER.matches(cleanIdentity) || cleanIdentity != cleanActive) {
            return false
        }
        return rumorTags.any { it.size >= 2 && it[0] == "p" && it[1].trim().equals(cleanIdentity, ignoreCase = true) }
    }

    fun parseRumorTags(tags: List<List<String>>): BaseChatPaymentTagPayload? {
        val seen = HashMap<String, String>(STRUCTURED_TAGS.size)
        for (tag in tags) {
            if (tag.isEmpty()) continue
            val name = tag[0]
            if (name.startsWith("kaspa_")) return null
            if (name !in STRUCTURED_TAGS) continue
            if (tag.size < 2) return null
            if (seen.put(name, tag[1]) != null) return null
        }

        val chainIdRaw = seen[TAG_CHAIN_ID] ?: return null
        if (chainIdRaw != BaseConstants.CHAIN_ID.toString()) return null

        val txId = seen[TAG_TXID]?.let(BaseRpcClient::parseStrictHash32) ?: return null
        val asset = AssetId.fromWireId(seen[TAG_ASSET])
            ?.takeIf { it == AssetId.USDC_BASE || it == AssetId.ETH_BASE }
            ?: return null
        val amountUnits = seen[TAG_AMOUNT_UNITS]?.let(BaseTipReceipt::parseStrictPositiveUint256)
            ?: return null
        val baseAddr = seen[TAG_BASE_ADDR]
            ?.let(Eip55::parse)
            ?.takeUnless(Eip55::isZeroAddress)
            ?.let(Eip55::checksum)
            ?: return null
        val evmFrom = seen[TAG_EVM_FROM]
            ?.let(Eip55::parse)
            ?.takeUnless(Eip55::isZeroAddress)
            ?.let(Eip55::checksum)
            ?: return null
        val evmSig = seen[TAG_EVM_SIG]
            ?.let(BaseTipReceipt::normalizeStrictSig65Hex)
            ?: return null

        val tipNoticeRaw = seen[TAG_TIP_NOTICE]
        val isTipNotice = when (tipNoticeRaw) {
            null -> false
            "1" -> true
            else -> return null
        }

        return BaseChatPaymentTagPayload(
            txId = txId,
            asset = asset,
            amountUnits = amountUnits,
            baseAddress = baseAddr,
            evmFrom = evmFrom,
            evmSig = evmSig,
            chainId = BaseConstants.CHAIN_ID,
            isTipNotice = isTipNotice
        )
    }

    fun targetsDifferentWallet(payloadAddress: String?, ownBaseAddress: String?): Boolean {
        val own20 = ownBaseAddress?.trim()?.let(Eip55::parse)?.takeUnless(Eip55::isZeroAddress)
            ?: return false
        val target20 = payloadAddress?.trim()?.let(Eip55::parse)?.takeUnless(Eip55::isZeroAddress)
            ?: return false
        return !target20.contentEquals(own20)
    }

    suspend fun verifyIncomingAgainstOwnAddress(
        payload: BaseChatPaymentTagPayload,
        senderNostrPubkey: String,
        recipientPubkey: String,
        ownBaseAddress: String?,
        messageId: String,
        db: BaseDatabase,
        rpc: BaseRpc,
        rateLimiter: TipVerificationRateLimiter? = null,
        nowMs: () -> Long = System::currentTimeMillis,
        accountStillCurrent: () -> Boolean = { true }
    ): BaseChatPaymentCheckResult {
        val wipeGenAtEntry = BaseDatabase.currentWipeGeneration()
        val isCurrent = {
            BaseDatabase.currentWipeGeneration() == wipeGenAtEntry &&
                !db.isClosedForWipe &&
                !FeedAccount.state.value.wiping &&
                !BaseWalletRuntime.isWiping() &&
                accountStillCurrent()
        }
        return try {
            verifyIncomingChecked(
                payload, senderNostrPubkey, recipientPubkey, ownBaseAddress, messageId,
                db, rpc, rateLimiter, nowMs, wipeGenAtEntry, isCurrent
            )
        } catch (_: BaseDatabaseClosedException) {
            BaseChatPaymentCheckResult.Unresolved(WALLET_WIPED_REASON)
        }
    }

    private suspend fun verifyIncomingChecked(
        payload: BaseChatPaymentTagPayload,
        senderNostrPubkey: String,
        recipientPubkey: String,
        ownBaseAddress: String?,
        messageId: String,
        db: BaseDatabase,
        rpc: BaseRpc,
        rateLimiter: TipVerificationRateLimiter?,
        nowMs: () -> Long,
        wipeGenAtEntry: Long,
        isCurrent: () -> Boolean
    ): BaseChatPaymentCheckResult {
        if (!isCurrent()) {
            return BaseChatPaymentCheckResult.Unresolved(WALLET_WIPED_REASON)
        }
        if (payload.chainId != BaseConstants.CHAIN_ID) {
            return BaseChatPaymentCheckResult.Refuted("Wrong chain_id: ${payload.chainId}")
        }
        if (payload.asset != AssetId.USDC_BASE && payload.asset != AssetId.ETH_BASE) {
            return BaseChatPaymentCheckResult.Refuted("Unsupported asset: ${payload.asset.wireId}")
        }
        val cleanTxId = BaseRpcClient.parseStrictHash32(payload.txId)
            ?: return BaseChatPaymentCheckResult.Refuted("Malformed base_txid")
        if (payload.amountUnits <= BigInteger.ZERO || payload.amountUnits > BaseConstants.MAX_UINT256) {
            return BaseChatPaymentCheckResult.Refuted("Invalid amount_units")
        }
        val claimed20 = Eip55.parse(payload.baseAddress)?.takeUnless(Eip55::isZeroAddress)
            ?: return BaseChatPaymentCheckResult.Refuted("Invalid base_addr")
        val cleanSender = senderNostrPubkey.lowercase(Locale.ROOT)
        val cleanRecipient = recipientPubkey.lowercase(Locale.ROOT)
        if (!HEX64_LOWER.matches(cleanSender) || !HEX64_LOWER.matches(cleanRecipient)) {
            return BaseChatPaymentCheckResult.Refuted("Invalid sender or recipient pubkey")
        }
        val cleanMessageId = messageId.trim()
        if (cleanMessageId.isEmpty()) {
            return BaseChatPaymentCheckResult.Refuted("Missing message id")
        }

        val evmFrom20 = Eip55.parse(payload.evmFrom)?.takeUnless(Eip55::isZeroAddress)
            ?: return BaseChatPaymentCheckResult.Refuted("Invalid evm_from")
        val cleanEvmFrom = Eip55.checksum(evmFrom20)
        val cleanEvmSig = BaseTipReceipt.normalizeStrictSig65Hex(payload.evmSig)
            ?: return BaseChatPaymentCheckResult.Refuted("Malformed evm_sig")
        if (!verifyPayerProof(
                asset = payload.asset,
                txId = cleanTxId,
                senderNostrPubkey = cleanSender,
                recipientPubkey = cleanRecipient,
                amountUnits = payload.amountUnits,
                evmFrom = cleanEvmFrom,
                evmSig = cleanEvmSig
            )
        ) {
            return BaseChatPaymentCheckResult.Refuted("Invalid evm_sig payer proof")
        }

        val own20 = ownBaseAddress?.trim()?.let(Eip55::parse)?.takeUnless(Eip55::isZeroAddress)
            ?: return BaseChatPaymentCheckResult.Unresolved("Own Base address unavailable")
        if (!claimed20.contentEquals(own20)) {
            return BaseChatPaymentCheckResult.Refuted("Claimed base_addr does not match own Base address")
        }

        val existingClaim = db.getVerifiedChatPaymentByTxId(cleanTxId)
        if (existingClaim != null) {
            val sameClaim = existingClaim.messageId == cleanMessageId &&
                existingClaim.senderPubkey == cleanSender &&
                existingClaim.asset == payload.asset &&
                existingClaim.amountUnits == payload.amountUnits &&
                existingClaim.ownerAddress.equals(Eip55.checksum(own20), ignoreCase = true)
            return if (sameClaim) {
                BaseChatPaymentCheckResult.Verified(
                    asset = existingClaim.asset,
                    verifiedAmountUnits = existingClaim.amountUnits
                )
            } else {
                BaseChatPaymentCheckResult.Refuted(ALREADY_CREDITED_REASON)
            }
        }

        if (rateLimiter != null && !rateLimiter.tryAcquire(nowMs())) {
            return BaseChatPaymentCheckResult.Unresolved("Verification rate limit reached")
        }

        return when (
            val outcome = BaseOnChainPaymentVerifier.verifyOnChain(
                rpc = rpc,
                asset = payload.asset,
                txId = cleanTxId,
                expectedRecipient20 = own20,
                expectedAmountUnits = payload.amountUnits,
                expectedEvmFrom20 = evmFrom20,
                distinguishNotFound = true
            )
        ) {
            is BaseOnChainCheckOutcome.Verified -> {
                val claim = db.tryClaimVerifiedChatPaymentIfCurrent(
                    entry = VerifiedBaseChatPaymentClaim(
                        txId = cleanTxId,
                        asset = payload.asset,
                        amountUnits = outcome.verifiedAmountUnits,
                        senderPubkey = cleanSender,
                        messageId = cleanMessageId,
                        checkedAtMs = nowMs(),
                        ownerAddress = Eip55.checksum(own20)
                    ),
                    expectedWipeGeneration = wipeGenAtEntry,
                    isCurrent = isCurrent
                )
                when (claim) {
                    BaseDatabase.TipClaimIfCurrentResult.CLAIMED -> BaseChatPaymentCheckResult.Verified(
                        asset = payload.asset,
                        verifiedAmountUnits = outcome.verifiedAmountUnits
                    )
                    BaseDatabase.TipClaimIfCurrentResult.ALREADY_CLAIMED ->
                        BaseChatPaymentCheckResult.Refuted(ALREADY_CREDITED_REASON)
                    BaseDatabase.TipClaimIfCurrentResult.WIPED ->
                        BaseChatPaymentCheckResult.Unresolved(WALLET_WIPED_REASON)
                }
            }
            is BaseOnChainCheckOutcome.Refuted -> BaseChatPaymentCheckResult.Refuted(outcome.reason)
            BaseOnChainCheckOutcome.NotFound -> BaseChatPaymentCheckResult.NotFound
            is BaseOnChainCheckOutcome.Unresolved -> BaseChatPaymentCheckResult.Unresolved(outcome.reason)
        }
    }

    private fun requireBaseAsset(asset: AssetId) {
        require(asset == AssetId.USDC_BASE || asset == AssetId.ETH_BASE) {
            "Base chat pay supports only usdc_base and eth_base, got ${asset.wireId}"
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
}
