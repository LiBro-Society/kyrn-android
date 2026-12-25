package app.kyrn.base

import app.kyrn.feed.FeedAccount
import app.kyrn.feed.ProfileMetadata
import app.kyrn.feed.ProfileVerifier
import app.kyrn.kaspa.TipVerificationRateLimiter
import app.kyrn.nostr.NostrKeyCrypto
import app.kyrn.nostr.NostrEvent
import app.kyrn.nostr.NostrKind
import app.kyrn.wallet.AssetAmount
import app.kyrn.wallet.AssetId
import kotlinx.coroutines.CancellationException
import java.io.IOException
import java.math.BigInteger
import java.util.Locale

sealed class BaseTipVerificationResult {
    data class Verified(
        val eventId: String,
        val txId: String,
        val postId: String?,
        val recipientPubkey: String,
        val recipientAddress: String,
        val asset: AssetId,
        val amountUnits: BigInteger,
        val evmFrom: String? = null,
        val senderVerified: Boolean = true
    ) : BaseTipVerificationResult() {
        val amount: AssetAmount
            get() = AssetAmount(asset, amountUnits)
    }

    data class Rejected(val reason: String) : BaseTipVerificationResult()
    data class Deferred(val reason: String) : BaseTipVerificationResult()
}

internal sealed class BaseOnChainCheckOutcome {
    data class Verified(
        val verifiedAmountUnits: BigInteger,
        val onChainFrom: String
    ) : BaseOnChainCheckOutcome()

    data class Refuted(val reason: String) : BaseOnChainCheckOutcome()
    data object NotFound : BaseOnChainCheckOutcome()
    data class Unresolved(val reason: String) : BaseOnChainCheckOutcome()
}

internal object BaseOnChainPaymentVerifier {
    private val USDC_CONTRACT_20: ByteArray = Eip55.parse(BaseConstants.USDC_CONTRACT)
        ?: error("Invalid BaseConstants.USDC_CONTRACT")

    private const val ADDRESS_TOPIC_ZERO_PREFIX_END: Int = 2 + 24

    internal fun decodeIndexedAddressTopic(topicHex: String): ByteArray? {
        val clean = BaseRpcClient.parseStrictHash32(topicHex) ?: return null
        for (i in 2 until ADDRESS_TOPIC_ZERO_PREFIX_END) {
            if (clean[i] != '0') return null
        }
        return Eip55.parse("0x" + clean.substring(ADDRESS_TOPIC_ZERO_PREFIX_END))
    }

    internal fun encodeIndexedAddressTopic(address: String): String {
        val addr20 = Eip55.parse(address)
            ?: throw IllegalArgumentException("Invalid EVM address")
        val lowerAddr = Eip55.checksum(addr20).removePrefix("0x").lowercase(Locale.ROOT)
        return "0x000000000000000000000000$lowerAddr"
    }

    suspend fun verifyOnChain(
        rpc: BaseRpc,
        asset: AssetId,
        txId: String,
        expectedRecipient20: ByteArray,
        expectedAmountUnits: BigInteger,
        expectedEvmFrom20: ByteArray,
        distinguishNotFound: Boolean
    ): BaseOnChainCheckOutcome {
        if (asset != AssetId.USDC_BASE && asset != AssetId.ETH_BASE) {
            return BaseOnChainCheckOutcome.Refuted("Unsupported Base asset: ${asset.wireId}")
        }
        val cleanTxId = BaseRpcClient.parseStrictHash32(txId)
            ?: return BaseOnChainCheckOutcome.Refuted("Malformed txid")
        if (expectedRecipient20.size != Eip55.ADDRESS_BYTES || Eip55.isZeroAddress(expectedRecipient20)) {
            return BaseOnChainCheckOutcome.Refuted("Invalid expected recipient address")
        }
        if (expectedAmountUnits <= BigInteger.ZERO || expectedAmountUnits > BaseConstants.MAX_UINT256) {
            return BaseOnChainCheckOutcome.Refuted("Invalid expected amount_units")
        }
        if (expectedEvmFrom20.size != Eip55.ADDRESS_BYTES || Eip55.isZeroAddress(expectedEvmFrom20)) {
            return BaseOnChainCheckOutcome.Refuted("Invalid expected evm_from")
        }

        val receipt = try {
            rpc.transactionReceipt(cleanTxId)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: BaseRpcException) {
            return BaseOnChainCheckOutcome.Unresolved("Base RPC unreachable: ${e.message}")
        } catch (e: IOException) {
            return BaseOnChainCheckOutcome.Unresolved("Network error fetching receipt: ${e.message}")
        }

        if (receipt == null) {
            if (!distinguishNotFound) {
                return BaseOnChainCheckOutcome.Unresolved("Transaction receipt not yet mined or unavailable")
            }
            val pendingTx = try {
                rpc.transactionByHash(cleanTxId)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: BaseRpcException) {
                return BaseOnChainCheckOutcome.Unresolved("Base RPC unreachable: ${e.message}")
            } catch (e: IOException) {
                return BaseOnChainCheckOutcome.Unresolved("Network error fetching transaction: ${e.message}")
            }
            return if (pendingTx == null) {
                BaseOnChainCheckOutcome.NotFound
            } else {
                BaseOnChainCheckOutcome.Unresolved("Transaction is pending and not yet mined")
            }
        }

        if (!receipt.transactionHash.equals(cleanTxId, ignoreCase = true)) {
            return BaseOnChainCheckOutcome.Unresolved("Receipt transaction hash mismatch")
        }
        if (receipt.blockNumber < BigInteger.ZERO || BaseRpcClient.parseStrictHash32(receipt.blockHash) == null) {
            return BaseOnChainCheckOutcome.Unresolved("Receipt missing valid block metadata")
        }
        val receiptFrom20 = Eip55.parse(receipt.from)?.takeUnless(Eip55::isZeroAddress)
            ?: return BaseOnChainCheckOutcome.Unresolved("Receipt has invalid sender address")
        if (!receipt.isSuccess) {
            return BaseOnChainCheckOutcome.Refuted("Transaction reverted on-chain (status 0x0)")
        }

        return when (asset) {
            AssetId.USDC_BASE -> verifyUsdcReceiptLogs(
                receipt = receipt,
                expectedRecipient20 = expectedRecipient20,
                expectedAmountUnits = expectedAmountUnits,
                expectedEvmFrom20 = expectedEvmFrom20
            )
            AssetId.ETH_BASE -> verifyEthTransaction(
                rpc = rpc,
                cleanTxId = cleanTxId,
                receipt = receipt,
                receiptFrom20 = receiptFrom20,
                expectedRecipient20 = expectedRecipient20,
                expectedAmountUnits = expectedAmountUnits,
                expectedEvmFrom20 = expectedEvmFrom20
            )
            AssetId.KAS -> BaseOnChainCheckOutcome.Refuted("Unsupported Base asset: ${asset.wireId}")
        }
    }

    private fun verifyUsdcReceiptLogs(
        receipt: BaseTransactionReceipt,
        expectedRecipient20: ByteArray,
        expectedAmountUnits: BigInteger,
        expectedEvmFrom20: ByteArray
    ): BaseOnChainCheckOutcome {
        var sawUsdcTransferToRecipient = false
        var highestMatchingShortfall: BigInteger? = null

        for (log in receipt.logs) {
            if (log.removed) continue
            val logAddr20 = Eip55.parse(log.address) ?: continue
            if (!logAddr20.contentEquals(USDC_CONTRACT_20)) continue
            if (log.topics.size != 3) continue
            if (!log.topics[0].equals(BaseConstants.ERC20_TRANSFER_TOPIC, ignoreCase = true)) continue

            val topicFrom20 = decodeIndexedAddressTopic(log.topics[1]) ?: continue
            if (!topicFrom20.contentEquals(expectedEvmFrom20)) continue

            val topicTo20 = decodeIndexedAddressTopic(log.topics[2]) ?: continue
            if (!topicTo20.contentEquals(expectedRecipient20)) continue

            val value = log.decodeUint256Data() ?: continue
            sawUsdcTransferToRecipient = true
            if (value >= expectedAmountUnits) {
                return BaseOnChainCheckOutcome.Verified(
                    verifiedAmountUnits = expectedAmountUnits,
                    onChainFrom = Eip55.checksum(expectedEvmFrom20)
                )
            }
            if (highestMatchingShortfall == null || value > highestMatchingShortfall) {
                highestMatchingShortfall = value
            }
        }

        return if (sawUsdcTransferToRecipient) {
            BaseOnChainCheckOutcome.Refuted(
                "Base USDC Transfer value $highestMatchingShortfall < claimed $expectedAmountUnits"
            )
        } else {
            BaseOnChainCheckOutcome.Refuted(
                "No matching Base USDC Transfer log from expected sender to recipient"
            )
        }
    }

    private suspend fun verifyEthTransaction(
        rpc: BaseRpc,
        cleanTxId: String,
        receipt: BaseTransactionReceipt,
        receiptFrom20: ByteArray,
        expectedRecipient20: ByteArray,
        expectedAmountUnits: BigInteger,
        expectedEvmFrom20: ByteArray
    ): BaseOnChainCheckOutcome {
        val tx = try {
            rpc.transactionByHash(cleanTxId)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: BaseRpcException) {
            return BaseOnChainCheckOutcome.Unresolved("Base RPC unreachable fetching transaction: ${e.message}")
        } catch (e: IOException) {
            return BaseOnChainCheckOutcome.Unresolved("Network error fetching transaction: ${e.message}")
        } ?: return BaseOnChainCheckOutcome.Unresolved("Transaction object unavailable from Base RPC")

        if (!tx.hash.equals(cleanTxId, ignoreCase = true)) {
            return BaseOnChainCheckOutcome.Unresolved("Transaction hash mismatch from Base RPC")
        }
        if (!tx.isMined ||
            tx.blockNumber != receipt.blockNumber ||
            !tx.blockHash.equals(receipt.blockHash, ignoreCase = true)
        ) {
            return BaseOnChainCheckOutcome.Unresolved("Transaction block metadata does not match mined receipt")
        }
        if (tx.chainId != null && tx.chainId != BaseConstants.CHAIN_ID_BIG) {
            return BaseOnChainCheckOutcome.Refuted("Transaction chainId mismatch: ${tx.chainId}")
        }

        val txFrom20 = Eip55.parse(tx.from)?.takeUnless(Eip55::isZeroAddress)
            ?: return BaseOnChainCheckOutcome.Unresolved("Transaction has invalid sender address")
        if (!txFrom20.contentEquals(receiptFrom20)) {
            return BaseOnChainCheckOutcome.Unresolved("Transaction sender disagrees with receipt sender")
        }
        if (!txFrom20.contentEquals(expectedEvmFrom20)) {
            return BaseOnChainCheckOutcome.Refuted("Transaction sender does not match evm_from")
        }

        val rawTo = tx.to
            ?: return BaseOnChainCheckOutcome.Refuted("Transaction has no recipient (contract creation)")
        val txTo20 = Eip55.parse(rawTo)?.takeUnless(Eip55::isZeroAddress)
            ?: return BaseOnChainCheckOutcome.Refuted("Transaction recipient is invalid or zero address")
        if (receipt.to != null) {
            val receiptTo20 = Eip55.parse(receipt.to)
            if (receiptTo20 == null || !receiptTo20.contentEquals(txTo20)) {
                return BaseOnChainCheckOutcome.Unresolved("Transaction recipient disagrees with receipt")
            }
        }
        if (!txTo20.contentEquals(expectedRecipient20)) {
            return BaseOnChainCheckOutcome.Refuted(
                "Transaction recipient does not match expected recipient (contract-internal ETH transfers are not accepted)"
            )
        }
        if (tx.value < expectedAmountUnits) {
            return BaseOnChainCheckOutcome.Refuted(
                "Transaction value ${tx.value} < claimed $expectedAmountUnits"
            )
        }
        return BaseOnChainCheckOutcome.Verified(
            verifiedAmountUnits = expectedAmountUnits,
            onChainFrom = Eip55.checksum(txFrom20)
        )
    }
}

class BaseTipReceiptVerifier(
    private val db: BaseDatabase,
    private val rpc: BaseRpc,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val rateLimiter: TipVerificationRateLimiter = sharedRateLimiter
) {
    private fun isWipedOrWiping(entryWipeGen: Long): Boolean =
        BaseDatabase.currentWipeGeneration() != entryWipeGen ||
            db.isClosedForWipe ||
            FeedAccount.state.value.wiping ||
            BaseWalletRuntime.isWiping()

    suspend fun verify(
        ev: NostrEvent,
        claimLock: Any? = null,
        onClaimed: ((BaseTipVerificationResult.Verified) -> Unit)? = null,
        recipientKind0EventFor: (pubkeyHex: String) -> NostrEvent?
    ): BaseTipVerificationResult {
        val wipeGenAtEntry = BaseDatabase.currentWipeGeneration()
        if (isWipedOrWiping(wipeGenAtEntry)) {
            return BaseTipVerificationResult.Deferred(WALLET_WIPED_REASON)
        }
        if (ev.kind != NostrKind.BASE_TIP_RECEIPT) {
            return BaseTipVerificationResult.Rejected("Wrong event kind")
        }
        if (ev.createdAt <= 0 ||
            !HEX64_LOWER.matches(ev.pubkey) ||
            !NostrKeyCrypto.isValidPublicKey(ev.pubkey) ||
            !ev.isValidSignature()
        ) {
            return BaseTipVerificationResult.Rejected("Invalid Nostr signature")
        }

        val payload = when (val parsed = BaseTipReceipt.parseTagsDetailed(ev.tags)) {
            is BaseTipReceipt.ParseResult.Ok -> parsed.payload
            is BaseTipReceipt.ParseResult.Invalid -> return BaseTipVerificationResult.Rejected(parsed.reason)
        }

        val senderNostrPubkey = ev.pubkey.lowercase(Locale.ROOT)
        val cleanEventId = ev.id.lowercase(Locale.ROOT)
        val validProof = BaseTipReceipt.verifyPayerProof(
            asset = payload.asset,
            txId = payload.txId,
            senderNostrPubkey = senderNostrPubkey,
            recipientPubkey = payload.recipientPubkey,
            amountUnits = payload.amountUnits,
            evmFrom = payload.evmFrom,
            evmSig = payload.evmSig
        )
        if (!validProof) {
            return BaseTipVerificationResult.Rejected("Invalid evm_sig payer proof")
        }
        val evmFrom20 = Eip55.parse(payload.evmFrom)?.takeUnless(Eip55::isZeroAddress)
            ?: return BaseTipVerificationResult.Rejected("Malformed evm_from")

        return try {
            if (isWipedOrWiping(wipeGenAtEntry)) {
                return BaseTipVerificationResult.Deferred(WALLET_WIPED_REASON)
            }

            val existingWinner = db.getVerifiedTipReceiptByTxId(payload.txId)
            if (existingWinner != null && existingWinner.eventId != cleanEventId) {
                return BaseTipVerificationResult.Rejected("Transaction already credited by another tip receipt")
            }

            val now = nowMs()
            val cached = db.getVerifiedTipReceipt(cleanEventId)
            if (cached != null) {
                if (cached.verified) {
                    val cachedFrom20 = cached.evmFrom?.let(Eip55::parse)?.takeUnless(Eip55::isZeroAddress)
                    if (cached.senderVerified && cachedFrom20 != null && cachedFrom20.contentEquals(evmFrom20)) {
                        val liveKind0 = recipientKind0EventFor(payload.recipientPubkey)
                        if (liveKind0 != null) {
                            if (!ProfileVerifier.isAcceptable(liveKind0, payload.recipientPubkey)) {
                                return BaseTipVerificationResult.Rejected(
                                    "Recipient profile event is not a valid signed kind 0"
                                )
                            }
                            val liveAddr20 = ProfileMetadata.parse(liveKind0.content)
                                ?.baseAddress
                                ?.let(Eip55::parse)
                                ?.takeUnless(Eip55::isZeroAddress)
                            val cachedAddr20 = Eip55.parse(cached.recipientAddress)
                            if (liveAddr20 == null || cachedAddr20 == null || !liveAddr20.contentEquals(cachedAddr20)) {
                                return BaseTipVerificationResult.Rejected(
                                    "Recipient kind 0 base_address changed or removed"
                                )
                            }
                        }
                        if (isWipedOrWiping(wipeGenAtEntry)) {
                            return BaseTipVerificationResult.Deferred(WALLET_WIPED_REASON)
                        }
                        val res = BaseTipVerificationResult.Verified(
                            eventId = cached.eventId,
                            txId = cached.txId,
                            postId = cached.postId.ifEmpty { null },
                            recipientPubkey = cached.recipientPubkey,
                            recipientAddress = cached.recipientAddress,
                            asset = cached.asset,
                            amountUnits = cached.amountUnits,
                            evmFrom = payload.evmFrom,
                            senderVerified = true
                        )
                        if (onClaimed != null) {
                            var wipedBeforeClaim = false
                            val invokeIfCurrent = {
                                if (isWipedOrWiping(wipeGenAtEntry)) {
                                    wipedBeforeClaim = true
                                } else {
                                    onClaimed(res)
                                }
                            }
                            if (claimLock != null) synchronized(claimLock) { invokeIfCurrent() } else invokeIfCurrent()
                            if (wipedBeforeClaim) {
                                return BaseTipVerificationResult.Deferred(WALLET_WIPED_REASON)
                            }
                        } else if (isWipedOrWiping(wipeGenAtEntry)) {
                            return BaseTipVerificationResult.Deferred(WALLET_WIPED_REASON)
                        }
                        return res
                    }
                } else if (now - cached.checkedAtMs < FAILED_RECHECK_TTL_MS) {
                    if (isWipedOrWiping(wipeGenAtEntry)) {
                        return BaseTipVerificationResult.Deferred(WALLET_WIPED_REASON)
                    }
                    return BaseTipVerificationResult.Rejected("Cached failed receipt")
                }
            }

            val kind0Event = recipientKind0EventFor(payload.recipientPubkey)
                ?: return BaseTipVerificationResult.Deferred("Recipient kind 0 profile not loaded")
            if (!ProfileVerifier.isAcceptable(kind0Event, payload.recipientPubkey)) {
                return BaseTipVerificationResult.Rejected(
                    "Recipient profile event is not a valid signed kind 0"
                )
            }
            val recipientProfile = ProfileMetadata.parse(kind0Event.content)
            val kind0Addr20 = recipientProfile?.baseAddress
                ?.let(Eip55::parse)
                ?.takeUnless(Eip55::isZeroAddress)
                ?: return BaseTipVerificationResult.Rejected(
                    "Recipient kind 0 profile has no valid base_address"
                )
            val claimedAddr20 = Eip55.parse(payload.baseAddress)
                ?: return BaseTipVerificationResult.Rejected("Invalid base_addr")
            val canonicalRecipientAddr = Eip55.checksum(kind0Addr20)

            if (!kind0Addr20.contentEquals(claimedAddr20)) {
                if (isWipedOrWiping(wipeGenAtEntry)) {
                    return BaseTipVerificationResult.Deferred(WALLET_WIPED_REASON)
                }
                val wrote = db.putVerifiedTipReceiptIfCurrent(
                    VerifiedBaseTipReceiptCache(
                        eventId = cleanEventId,
                        txId = payload.txId,
                        asset = payload.asset,
                        chainId = payload.chainId,
                        postId = payload.postId ?: "",
                        recipientPubkey = payload.recipientPubkey,
                        recipientAddress = payload.baseAddress,
                        amountUnits = payload.amountUnits,
                        verified = false,
                        checkedAtMs = now,
                        evmFrom = payload.evmFrom,
                        senderVerified = false
                    ),
                    expectedWipeGeneration = wipeGenAtEntry,
                    isCurrent = { !isWipedOrWiping(wipeGenAtEntry) }
                )
                return if (!wrote || isWipedOrWiping(wipeGenAtEntry)) {
                    BaseTipVerificationResult.Deferred(WALLET_WIPED_REASON)
                } else {
                    BaseTipVerificationResult.Rejected(
                        "Claimed base_addr does not match recipient kind 0 base_address"
                    )
                }
            }

            if (!rateLimiter.tryAcquire(now)) {
                return BaseTipVerificationResult.Deferred("Verification rate limit reached")
            }

            val onChain = BaseOnChainPaymentVerifier.verifyOnChain(
                rpc = rpc,
                asset = payload.asset,
                txId = payload.txId,
                expectedRecipient20 = kind0Addr20,
                expectedAmountUnits = payload.amountUnits,
                expectedEvmFrom20 = evmFrom20,
                distinguishNotFound = false
            )

            if (isWipedOrWiping(wipeGenAtEntry)) {
                return BaseTipVerificationResult.Deferred(WALLET_WIPED_REASON)
            }

            when (onChain) {
                is BaseOnChainCheckOutcome.Unresolved ->
                    BaseTipVerificationResult.Deferred(onChain.reason)
                BaseOnChainCheckOutcome.NotFound ->
                    BaseTipVerificationResult.Deferred("Transaction not yet mined or not found")
                is BaseOnChainCheckOutcome.Refuted -> {
                    val wrote = db.putVerifiedTipReceiptIfCurrent(
                        VerifiedBaseTipReceiptCache(
                            eventId = cleanEventId,
                            txId = payload.txId,
                            asset = payload.asset,
                            chainId = payload.chainId,
                            postId = payload.postId ?: "",
                            recipientPubkey = payload.recipientPubkey,
                            recipientAddress = canonicalRecipientAddr,
                            amountUnits = payload.amountUnits,
                            verified = false,
                            checkedAtMs = now,
                            evmFrom = payload.evmFrom,
                            senderVerified = false
                        ),
                        expectedWipeGeneration = wipeGenAtEntry,
                        isCurrent = { !isWipedOrWiping(wipeGenAtEntry) }
                    )
                    if (!wrote || isWipedOrWiping(wipeGenAtEntry)) {
                        BaseTipVerificationResult.Deferred(WALLET_WIPED_REASON)
                    } else {
                        BaseTipVerificationResult.Rejected(onChain.reason)
                    }
                }
                is BaseOnChainCheckOutcome.Verified -> {
                    val entry = VerifiedBaseTipReceiptCache(
                        eventId = cleanEventId,
                        txId = payload.txId,
                        asset = payload.asset,
                        chainId = payload.chainId,
                        postId = payload.postId ?: "",
                        recipientPubkey = payload.recipientPubkey,
                        recipientAddress = canonicalRecipientAddr,
                        amountUnits = onChain.verifiedAmountUnits,
                        verified = true,
                        checkedAtMs = now,
                        evmFrom = payload.evmFrom,
                        senderVerified = true
                    )
                    var claimOutcome: BaseTipVerificationResult? = null
                    val claimAndRecord = {
                        if (isWipedOrWiping(wipeGenAtEntry)) {
                            claimOutcome = BaseTipVerificationResult.Deferred(WALLET_WIPED_REASON)
                        } else {
                            when (
                                db.tryClaimVerifiedTipReceiptIfCurrent(
                                    entry = entry,
                                    expectedWipeGeneration = wipeGenAtEntry,
                                    isCurrent = { !isWipedOrWiping(wipeGenAtEntry) }
                                )
                            ) {
                                BaseDatabase.TipClaimIfCurrentResult.CLAIMED -> {
                                    if (isWipedOrWiping(wipeGenAtEntry)) {
                                        claimOutcome = BaseTipVerificationResult.Deferred(WALLET_WIPED_REASON)
                                    } else {
                                        val res = BaseTipVerificationResult.Verified(
                                            eventId = cleanEventId,
                                            txId = payload.txId,
                                            postId = payload.postId,
                                            recipientPubkey = payload.recipientPubkey,
                                            recipientAddress = canonicalRecipientAddr,
                                            asset = payload.asset,
                                            amountUnits = onChain.verifiedAmountUnits,
                                            evmFrom = payload.evmFrom,
                                            senderVerified = true
                                        )
                                        onClaimed?.invoke(res)
                                        claimOutcome = res
                                    }
                                }
                                BaseDatabase.TipClaimIfCurrentResult.ALREADY_CLAIMED -> {
                                    claimOutcome = BaseTipVerificationResult.Rejected(
                                        "Transaction already credited by another tip receipt"
                                    )
                                }
                                BaseDatabase.TipClaimIfCurrentResult.WIPED -> {
                                    claimOutcome = BaseTipVerificationResult.Deferred(WALLET_WIPED_REASON)
                                }
                            }
                        }
                    }
                    if (claimLock != null) synchronized(claimLock) { claimAndRecord() } else claimAndRecord()
                    claimOutcome!!
                }
            }
        } catch (_: BaseDatabaseClosedException) {
            BaseTipVerificationResult.Deferred(WALLET_WIPED_REASON)
        }
    }

    companion object {
        const val DEFAULT_MAX_CHECKS_PER_MINUTE: Int = 20
        const val FAILED_RECHECK_TTL_MS: Long = 30_000L
        const val WALLET_WIPED_REASON: String = "Wallet wiped"
        private val HEX64_LOWER = Regex("^[0-9a-f]{64}$")

        val sharedRateLimiter: TipVerificationRateLimiter =
            TipVerificationRateLimiter(DEFAULT_MAX_CHECKS_PER_MINUTE)

        fun kind0EventLookup(
            memoryLookup: (pubkeyHex: String) -> NostrEvent? = { null },
            dbLookup: (pubkeyHex: String) -> NostrEvent? = { null }
        ): (pubkeyHex: String) -> NostrEvent? = { pubkey ->
            val norm = pubkey.trim().lowercase(Locale.ROOT)
            val mem = memoryLookup(norm)
            val persisted = dbLookup(norm)
            when {
                mem != null && persisted != null -> ProfileVerifier.newer(persisted, mem)
                mem != null -> mem
                else -> persisted
            }
        }
    }
}
