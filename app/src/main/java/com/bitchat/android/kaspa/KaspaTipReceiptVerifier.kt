package com.bitchat.android.kaspa

import com.bitchat.android.kaspa.core.KaspaAddress
import com.bitchat.android.kaspa.core.KaspaUnit
import com.bitchat.android.kaspa.core.Schnorr
import com.bitchat.android.kaspa.core.TransactionResponse
import com.bitchat.android.nostr.NostrCrypto
import com.bitchat.android.nostr.NostrEvent
import com.bitchat.android.nostr.NostrKind
import com.bitchat.android.nostr.hexToByteArray
import com.bitchat.android.nostr.toHexString
import kotlinx.coroutines.CancellationException
import java.security.MessageDigest

sealed class TipVerificationResult {
    data class Verified(
        val eventId: String,
        val txId: String,
        val postId: String?,
        val recipientPubkey: String,
        val recipientAddress: String,
        val amountSompi: Long,
        val senderVerified: Boolean = false,
        val supersededEventId: String? = null
    ) : TipVerificationResult()

    data class Rejected(val reason: String) : TipVerificationResult()
    data class Deferred(val reason: String) : TipVerificationResult()
}

class TipVerificationRateLimiter(
    private val maxChecksPerMinute: Int = KaspaTipReceiptVerifier.DEFAULT_MAX_CHECKS_PER_MINUTE
) {
    private val checkTimestampsMs = ArrayDeque<Long>()

    @Synchronized
    fun tryAcquire(nowMs: Long): Boolean {
        val cutoff = nowMs - 60_000L
        while (checkTimestampsMs.isNotEmpty() && checkTimestampsMs.first() < cutoff) {
            checkTimestampsMs.removeFirst()
        }
        if (checkTimestampsMs.size >= maxChecksPerMinute) return false
        checkTimestampsMs.addLast(nowMs)
        return true
    }

    @Synchronized
    fun reset() {
        checkTimestampsMs.clear()
    }
}

/**
 * Verifier for incoming Nostr kind-9736 (`KASPA_TIP_RECEIPT`) events.
 * Prevents fake tip counts/alerts by requiring an accepted on-chain Kaspa transaction whose outputs
 * pay at least the claimed sompi amount to the recipient's verified profile `kaspa_address`, with
 * SQLite caching and sliding-window rate limiting (<= 20 REST checks/minute).
 */
class KaspaTipReceiptVerifier(
    private val db: KaspaDatabase,
    private val api: KaspaApi,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val rateLimiter: TipVerificationRateLimiter = sharedRateLimiter
) {

    suspend fun verify(
        ev: NostrEvent,
        claimLock: Any? = null,
        onClaimed: ((TipVerificationResult.Verified) -> Unit)? = null,
        profileAddressFor: (pubkeyHex: String) -> String?
    ): TipVerificationResult {
        if (ev.kind != NostrKind.KASPA_TIP_RECEIPT) {
            return TipVerificationResult.Rejected("Wrong event kind")
        }
        // Note: NostrEvent.isValid() rejects empty content, which is valid/default for 1-tap tip receipts.
        if (ev.createdAt <= 0 || !NostrCrypto.isValidPublicKey(ev.pubkey) || !ev.isValidSignature()) {
            return TipVerificationResult.Rejected("Invalid Nostr signature")
        }

        val txId = tagValue(ev, "txid")?.trim()?.lowercase()
            ?.takeIf { HEX64.matches(it) }
            ?: return TipVerificationResult.Rejected("Missing or malformed txid")

        val recipientPubkey = tagValue(ev, "p")?.trim()?.lowercase()
            ?.takeIf { HEX64.matches(it) }
            ?: return TipVerificationResult.Rejected("Missing recipient pubkey")

        val claimedAddr = tagValue(ev, "kaspa_addr")?.trim()?.lowercase()
            ?.takeIf { KaspaAddress.isValid(it) }
            ?: return TipVerificationResult.Rejected("Invalid kaspa_addr")

        val amountSompi = tagValue(ev, "amount_sompi")?.trim()?.toLongOrNull()
            ?.takeIf { it > 0L && it <= KaspaUnit.MAX_TYPED_SOMPI }
            ?: return TipVerificationResult.Rejected("Missing or invalid amount_sompi")

        val postId = tagValue(ev, "e")?.trim()?.lowercase()
            ?.takeIf { HEX64.matches(it) }

        val hasKaspaSig = !tagValue(ev, "kaspa_sig").isNullOrBlank()
        val existingWinner = db.getVerifiedReceiptByTxId(txId)
        if (existingWinner != null && existingWinner.eventId != ev.id.lowercase()) {
            val canSupersede = hasKaspaSig && existingWinner.senderPubkey.isNullOrBlank()
            if (!canSupersede) {
                return TipVerificationResult.Rejected("Transaction already credited by another tip receipt")
            }
        }

        val now = nowMs()
        val cached = db.getVerifiedReceipt(ev.id)
        if (cached != null) {
            if (cached.verified) {
                val currentProfileAddr = profileAddressFor(recipientPubkey)?.trim()?.lowercase()
                if (currentProfileAddr != null && currentProfileAddr != cached.recipientAddress) {
                    return TipVerificationResult.Rejected("Recipient profile Kaspa address changed")
                }
                val res = TipVerificationResult.Verified(
                    eventId = cached.eventId,
                    txId = cached.txId,
                    postId = postId,
                    recipientPubkey = cached.recipientPubkey,
                    recipientAddress = cached.recipientAddress,
                    amountSompi = cached.amountSompi,
                    senderVerified = !cached.senderPubkey.isNullOrBlank(),
                    supersededEventId = cached.supersededEventId
                )
                if (onClaimed != null) {
                    if (claimLock != null) synchronized(claimLock) { onClaimed(res) } else onClaimed(res)
                }
                return res
            } else if (now - cached.checkedAtMs < FAILED_RECHECK_TTL_MS) {
                return TipVerificationResult.Rejected("Cached failed receipt")
            }
        }

        val profileAddr = profileAddressFor(recipientPubkey)?.trim()?.lowercase()
            ?.takeIf { KaspaAddress.isValid(it) }
            ?: return TipVerificationResult.Deferred("Recipient profile kaspa_address not loaded")

        if (profileAddr != claimedAddr) {
            db.putVerifiedReceipt(
                VerifiedTipReceiptCache(ev.id, txId, postId ?: "", recipientPubkey, claimedAddr, amountSompi, verified = false, checkedAtMs = now)
            )
            return TipVerificationResult.Rejected("Claimed address does not match recipient profile")
        }

        if (!rateLimiter.tryAcquire(now)) {
            return TipVerificationResult.Deferred("Verification rate limit reached")
        }

        val tx: TransactionResponse? = try {
            api.getTransaction(txId)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            return TipVerificationResult.Deferred("Network error verifying transaction")
        }

        if (tx == null) {
            db.putVerifiedReceipt(
                VerifiedTipReceiptCache(ev.id, txId, postId ?: "", recipientPubkey, claimedAddr, amountSompi, verified = false, checkedAtMs = now)
            )
            return TipVerificationResult.Rejected("Transaction not found on Kaspa")
        }

        @Suppress("USELESS_CAST")
        val returnedTxId = (tx.transactionId as String?)?.trim()
        if (returnedTxId.isNullOrEmpty() || !returnedTxId.equals(txId, ignoreCase = true)) {
            return TipVerificationResult.Rejected("Transaction ID mismatch from server")
        }

        if (tx.isAccepted != true) {
            // Do not permanently cache unaccepted tx as false — may accept shortly
            return TipVerificationResult.Deferred("Transaction not yet accepted")
        }

        val paidToRecipient = sumOutputsToAddress(tx, profileAddr)
        val ok = paidToRecipient >= amountSompi
        val kaspaSigTag = tagValue(ev, "kaspa_sig")?.trim()?.lowercase()
        var senderVerified = false
        if (ok && kaspaSigTag != null) {
            if (!HEX128.matches(kaspaSigTag)) {
                db.putVerifiedReceipt(
                    VerifiedTipReceiptCache(ev.id, txId, postId ?: "", recipientPubkey, profileAddr, amountSompi, verified = false, checkedAtMs = now)
                )
                return TipVerificationResult.Rejected("Malformed kaspa_sig payer proof")
            }
            @Suppress("UNCHECKED_CAST")
            val txInputs = (tx.inputs as List<com.bitchat.android.kaspa.core.TransactionInput?>?).orEmpty()
            if (verifyPayerSignature(tx, ev.pubkey, txId, kaspaSigTag)) {
                senderVerified = true
            } else if (!tx.isCoinbase && (txInputs.isEmpty() || txInputs.any { it == null || it.previousOutpointAddress.isNullOrBlank() })) {
                return TipVerificationResult.Deferred("Transaction inputs missing previous outpoint addresses")
            } else {
                db.putVerifiedReceipt(
                    VerifiedTipReceiptCache(ev.id, txId, postId ?: "", recipientPubkey, profileAddr, amountSompi, verified = false, checkedAtMs = now)
                )
                return TipVerificationResult.Rejected("Invalid kaspa_sig payer proof")
            }
        }
        val entry = VerifiedTipReceiptCache(
            eventId = ev.id,
            txId = txId,
            postId = postId ?: "",
            recipientPubkey = recipientPubkey,
            recipientAddress = profileAddr,
            amountSompi = amountSompi,
            verified = ok,
            checkedAtMs = now,
            senderPubkey = if (senderVerified) ev.pubkey.trim().lowercase() else null
        )
        if (ok) {
            var claimedResult: TipVerificationResult.Verified? = null
            val claimAndRecord = {
                val claim = db.tryClaimVerifiedReceiptWithSupersede(entry)
                if (claim.won) {
                    val res = TipVerificationResult.Verified(
                        eventId = ev.id,
                        txId = txId,
                        postId = postId,
                        recipientPubkey = recipientPubkey,
                        recipientAddress = profileAddr,
                        amountSompi = amountSompi,
                        senderVerified = senderVerified,
                        supersededEventId = claim.supersededEventId
                    )
                    claimedResult = res
                    onClaimed?.invoke(res)
                }
                claim.won
            }
            val won = if (claimLock != null) synchronized(claimLock) { claimAndRecord() } else claimAndRecord()
            if (!won) {
                return TipVerificationResult.Rejected("Transaction already credited by another tip receipt")
            }
            return claimedResult!!
        } else {
            db.putVerifiedReceipt(entry)
            return TipVerificationResult.Rejected("Transaction outputs paid $paidToRecipient < claimed $amountSompi")
        }
    }

    companion object {
        const val DEFAULT_MAX_CHECKS_PER_MINUTE = 20
        const val FAILED_RECHECK_TTL_MS = 30_000L
        const val TIP_RECEIPT_SIG_DOMAIN = "kaspa-tip-receipt-v1"
        private val HEX64 = Regex("^[0-9a-f]{64}$")
        private val HEX128 = Regex("^[0-9a-f]{128}$")

        val sharedRateLimiter = TipVerificationRateLimiter(DEFAULT_MAX_CHECKS_PER_MINUTE)

        @Volatile
        var apiOverrideForTests: KaspaApi? = null

        private fun tagValue(ev: NostrEvent, name: String): String? =
            ev.tags.firstOrNull { it.size >= 2 && it[0] == name }?.get(1)

        /** Computes `SHA256("kaspa-tip-receipt-v1" || receipt_author_pubkey || txid)`. */
        fun tipReceiptSigHash(receiptAuthorPubkeyHex: String, txIdHex: String): ByteArray {
            val cleanPub = receiptAuthorPubkeyHex.trim().lowercase()
            val cleanTxId = txIdHex.trim().lowercase()
            require(HEX64.matches(cleanPub)) { "Invalid receipt author pubkey" }
            require(HEX64.matches(cleanTxId)) { "Invalid txid" }
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update(TIP_RECEIPT_SIG_DOMAIN.toByteArray(Charsets.UTF_8))
            digest.update(cleanPub.toByteArray(Charsets.UTF_8))
            digest.update(cleanTxId.toByteArray(Charsets.UTF_8))
            return digest.digest()
        }

        /** Signs the payer proof with the paying Kaspa wallet key (returns 128-char lowercase hex). */
        fun signPayerProof(receiptAuthorPubkeyHex: String, txIdHex: String, walletPrivateKey: ByteArray): String {
            val msgHash = tipReceiptSigHash(receiptAuthorPubkeyHex, txIdHex)
            return Schnorr.sign(msgHash, walletPrivateKey).toHexString()
        }

        /**
         * Verifies that [kaspaSigHex] is a valid BIP-340 Schnorr signature over [tipReceiptSigHash]
         * by the x-only public key of at least one resolved transaction input's `previous_outpoint_address`.
         */
        fun verifyPayerSignature(
            tx: TransactionResponse,
            receiptAuthorPubkeyHex: String,
            txIdHex: String,
            kaspaSigHex: String
        ): Boolean {
            val cleanPub = receiptAuthorPubkeyHex.trim().lowercase()
            val cleanTxId = txIdHex.trim().lowercase()
            val cleanSig = kaspaSigHex.trim().lowercase()
            if (!HEX64.matches(cleanPub) || !HEX64.matches(cleanTxId) || !HEX128.matches(cleanSig)) return false
            val sigBytes = runCatching { cleanSig.hexToByteArray() }.getOrNull() ?: return false
            if (sigBytes.size != 64) return false
            val msgHash = tipReceiptSigHash(cleanPub, cleanTxId)
            @Suppress("UNCHECKED_CAST")
            val txInputs = (tx.inputs as List<com.bitchat.android.kaspa.core.TransactionInput?>?).orEmpty()
            for (inp in txInputs) {
                val addr = inp?.previousOutpointAddress?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: continue
                val decoded = runCatching { KaspaAddress.decode(addr) }.getOrNull() ?: continue
                val (version, payload) = decoded
                if (version == 0.toByte() && payload.size == 32 && Schnorr.verify(msgHash, sigBytes, payload)) {
                    return true
                }
            }
            return false
        }

        @Suppress("UNCHECKED_CAST", "USELESS_CAST")
        fun sumOutputsToAddress(tx: TransactionResponse, targetAddress: String): Long {
            val cleanTarget = targetAddress.trim().lowercase()
            if (!KaspaAddress.isValid(cleanTarget)) return 0L
            val (version, _) = runCatching { KaspaAddress.decode(cleanTarget) }.getOrNull() ?: return 0L
            val expectedType = when (version.toInt() and 0xff) {
                0 -> "pubkey"
                1 -> "pubkeyecdsa"
                8 -> "scripthash"
                else -> return 0L
            }
            val targetScriptHex = runCatching { KaspaAddress.getScriptPublicKey(cleanTarget) }.getOrNull() ?: return 0L
            val txOutputs = (tx.outputs as List<com.bitchat.android.kaspa.core.TransactionOutput?>?) ?: return 0L
            var total = 0L
            for (out in txOutputs) {
                if (out == null) continue
                if (!out.isPlainOutputForScript(targetScriptHex, expectedType)) continue
                if (out.amount > 0L) {
                    total = try {
                        Math.addExact(total, out.amount)
                    } catch (_: ArithmeticException) {
                        return 0L
                    }
                }
            }
            return total
        }
    }
}
