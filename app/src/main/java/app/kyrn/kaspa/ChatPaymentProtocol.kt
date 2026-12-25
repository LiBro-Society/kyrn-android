package app.kyrn.kaspa

import app.kyrn.kaspa.core.KaspaAddress
import app.kyrn.kaspa.core.KaspaUnit
import app.kyrn.kaspa.core.Schnorr
import app.kyrn.kaspa.core.TransactionInput
import app.kyrn.kaspa.core.TransactionResponse
import app.kyrn.nostr.NostrKind
import app.kyrn.nostr.hexToByteArray
import app.kyrn.nostr.toHexString
import kotlinx.coroutines.CancellationException
import java.security.MessageDigest

data class ChatPaymentTagPayload(
    val txId: String,
    val amountSompi: Long,
    val address: String,
    val kaspaSigHex: String? = null,
    val pendingOffline: Boolean = false,
    val isTipNotice: Boolean = false,
    val witnessReceipts: List<KaspaWitnessReceipt> = emptyList()
)

sealed class DirectChatPaymentCheckResult {
    data class Verified(val verifiedAmountSompi: Long) : DirectChatPaymentCheckResult()
    data object Refuted : DirectChatPaymentCheckResult()
    data object NotFound : DirectChatPaymentCheckResult()
    data object Unresolved : DirectChatPaymentCheckResult()
}

object ChatPaymentProtocol {
    const val TAG_TXID = "kaspa_txid"
    const val TAG_AMOUNT_SOMPI = "amount_sompi"
    const val TAG_ADDRESS = "address"
    const val TAG_KASPA_SIG = "kaspa_sig"
    const val TAG_OFFLINE_PENDING = "offline_pending"
    const val TAG_TIP_NOTICE = "kaspa_tip_notice"
    const val TAG_WITNESS_RECEIPTS = "kaspa_receipts"
    const val CHAT_PAYMENT_SIG_DOMAIN = "kaspa-chat-payment-v1"

    private val HEX64 = Regex("^[0-9a-f]{64}$")
    private val HEX128 = Regex("^[0-9a-f]{128}$")

    fun readableContent(amountSompi: Long): String = "Sent ${KaspaUnit.plain(amountSompi)} \$KAS"

    fun buildExtraTags(
        txId: String,
        amountSompi: Long,
        address: String,
        kaspaSigHex: String? = null,
        pendingOffline: Boolean = false,
        isTipNotice: Boolean = false,
        witnessReceipts: List<KaspaWitnessReceipt> = emptyList()
    ): List<List<String>> {
        val base = mutableListOf(
            listOf(TAG_TXID, txId.trim().lowercase()),
            listOf(TAG_AMOUNT_SOMPI, amountSompi.toString()),
            listOf(TAG_ADDRESS, address.trim().lowercase())
        )
        val cleanSig = kaspaSigHex?.trim()?.lowercase()
        if (!cleanSig.isNullOrEmpty()) {
            base.add(listOf(TAG_KASPA_SIG, cleanSig))
        }
        if (pendingOffline) {
            base.add(listOf(TAG_OFFLINE_PENDING, "1"))
        }
        if (isTipNotice) {
            base.add(listOf(TAG_TIP_NOTICE, "1"))
        }
        if (witnessReceipts.isNotEmpty()) {
            val encodedReceipts = KaspaWitnessReceiptCodec.encodeReceiptsTagJson(witnessReceipts)
            if (!encodedReceipts.isNullOrEmpty()) {
                base.add(listOf(TAG_WITNESS_RECEIPTS, encodedReceipts))
            }
        }
        return base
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
        val cleanIdentity = identityPubkeyHex.trim().lowercase()
        val cleanActive = activeAccountPubkeyHex?.trim()?.lowercase()
        if (cleanActive.isNullOrEmpty() || !HEX64.matches(cleanIdentity) || cleanIdentity != cleanActive) {
            return false
        }
        return rumorTags.any { it.size >= 2 && it[0] == "p" && it[1].trim().equals(cleanIdentity, ignoreCase = true) }
    }

    fun parseRumorTags(tags: List<List<String>>): ChatPaymentTagPayload? {
        val txId = tags.firstOrNull { it.size >= 2 && it[0] == TAG_TXID }?.get(1)?.trim()?.lowercase()
            ?.takeIf { HEX64.matches(it) } ?: return null
        val amountSompi = tags.firstOrNull { it.size >= 2 && it[0] == TAG_AMOUNT_SOMPI }?.get(1)?.trim()?.toLongOrNull()
            ?.takeIf { it in 1L..KaspaUnit.MAX_TYPED_SOMPI } ?: return null
        val address = tags.firstOrNull { it.size >= 2 && it[0] == TAG_ADDRESS }?.get(1)?.trim()?.lowercase()
            ?.takeIf { KaspaAddress.isValid(it) } ?: return null
        val kaspaSigHex = tags.firstOrNull { it.size >= 2 && it[0] == TAG_KASPA_SIG }?.get(1)?.trim()?.lowercase()
            ?.takeIf { HEX128.matches(it) }
        val pendingOffline = tags.any { it.size >= 2 && it[0] == TAG_OFFLINE_PENDING && it[1].trim() == "1" }
        val isTipNotice = tags.any { it.size >= 2 && it[0] == TAG_TIP_NOTICE && it[1].trim() == "1" }
        val witnessReceipts = tags.firstOrNull { it.size >= 2 && it[0] == TAG_WITNESS_RECEIPTS }
            ?.get(1)
            ?.let { KaspaWitnessReceiptCodec.parseReceiptsTagJson(it) }
            .orEmpty()
        return ChatPaymentTagPayload(
            txId = txId,
            amountSompi = amountSompi,
            address = address,
            kaspaSigHex = kaspaSigHex,
            pendingOffline = pendingOffline,
            isTipNotice = isTipNotice,
            witnessReceipts = witnessReceipts
        )
    }

    fun targetsDifferentWallet(payloadAddress: String?, ownWalletAddress: String?): Boolean {
        val own = ownWalletAddress?.trim()?.lowercase()?.takeIf { KaspaAddress.isValid(it) } ?: return false
        val target = payloadAddress?.trim()?.lowercase()?.takeIf { KaspaAddress.isValid(it) } ?: return false
        return !target.equals(own, ignoreCase = true)
    }

    fun isLocallyValidForVerification(
        payload: ChatPaymentTagPayload,
        senderPubkeyHex: String,
        recipientPubkeyHex: String,
        ownWalletAddress: String?
    ): Boolean {
        val ownAddr = ownWalletAddress?.trim()?.lowercase()?.takeIf { KaspaAddress.isValid(it) } ?: return false
        if (!payload.address.trim().equals(ownAddr, ignoreCase = true)) return false
        val cleanSender = senderPubkeyHex.trim().lowercase()
        val cleanRecipient = recipientPubkeyHex.trim().lowercase()
        val cleanTx = payload.txId.trim().lowercase()
        val cleanSig = payload.kaspaSigHex?.trim()?.lowercase() ?: return false
        return payload.amountSompi in 1L..KaspaUnit.MAX_TYPED_SOMPI &&
            HEX64.matches(cleanSender) &&
            HEX64.matches(cleanRecipient) &&
            HEX64.matches(cleanTx) &&
            HEX128.matches(cleanSig)
    }

    fun chatPaymentSigHash(senderPubkeyHex: String, recipientPubkeyHex: String, txIdHex: String): ByteArray {
        val cleanSender = senderPubkeyHex.trim().lowercase()
        val cleanRecipient = recipientPubkeyHex.trim().lowercase()
        val cleanTxId = txIdHex.trim().lowercase()
        require(HEX64.matches(cleanSender)) { "Invalid sender pubkey" }
        require(HEX64.matches(cleanRecipient)) { "Invalid recipient pubkey" }
        require(HEX64.matches(cleanTxId)) { "Invalid txid" }
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(CHAT_PAYMENT_SIG_DOMAIN.toByteArray(Charsets.UTF_8))
        digest.update(cleanSender.toByteArray(Charsets.UTF_8))
        digest.update(cleanRecipient.toByteArray(Charsets.UTF_8))
        digest.update(cleanTxId.toByteArray(Charsets.UTF_8))
        return digest.digest()
    }

    fun signPayerProof(
        senderPubkeyHex: String,
        recipientPubkeyHex: String,
        txIdHex: String,
        walletPrivateKey: ByteArray
    ): String {
        val msgHash = chatPaymentSigHash(senderPubkeyHex, recipientPubkeyHex, txIdHex)
        return Schnorr.sign(msgHash, walletPrivateKey).toHexString()
    }

    fun verifyPayerSignature(
        tx: TransactionResponse,
        senderPubkeyHex: String,
        recipientPubkeyHex: String,
        txIdHex: String,
        kaspaSigHex: String
    ): Boolean {
        val cleanSender = senderPubkeyHex.trim().lowercase()
        val cleanRecipient = recipientPubkeyHex.trim().lowercase()
        val cleanTxId = txIdHex.trim().lowercase()
        val cleanSig = kaspaSigHex.trim().lowercase()
        if (!HEX64.matches(cleanSender) || !HEX64.matches(cleanRecipient) || !HEX64.matches(cleanTxId) || !HEX128.matches(cleanSig)) {
            return false
        }
        val sigBytes = runCatching { cleanSig.hexToByteArray() }.getOrNull() ?: return false
        if (sigBytes.size != 64) return false
        val msgHash = chatPaymentSigHash(cleanSender, cleanRecipient, cleanTxId)
        @Suppress("UNCHECKED_CAST")
        val txInputs = (tx.inputs as List<TransactionInput?>?).orEmpty()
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

    fun verifyIncomingOfflineWithWitnesses(
        payload: ChatPaymentTagPayload,
        senderPubkeyHex: String,
        recipientPubkeyHex: String,
        ownWalletAddress: String?,
        policy: KaspaWitnessPolicy = KaspaWitnessPolicy.DEFAULT
    ): VerifiedWitnessQuorum? {
        if (payload.pendingOffline || payload.witnessReceipts.isEmpty()) return null
        if (!isLocallyValidForVerification(payload, senderPubkeyHex, recipientPubkeyHex, ownWalletAddress)) {
            return null
        }
        val ownAddr = ownWalletAddress!!.trim().lowercase()
        return KaspaWitnessVerifier.verifyQuorum(
            receipts = payload.witnessReceipts,
            expectedTxId = payload.txId,
            expectedAddress = ownAddr,
            expectedAmountSompi = payload.amountSompi,
            policy = policy
        )
    }

    suspend fun verifyIncomingAgainstOwnAddress(
        payload: ChatPaymentTagPayload,
        senderPubkeyHex: String,
        recipientPubkeyHex: String,
        ownWalletAddress: String?,
        api: KaspaApi,
        onReachabilityError: ((Throwable) -> Unit)? = null
    ): Long? {
        val result = verifyIncomingAgainstOwnAddressDetailed(
            payload = payload,
            senderPubkeyHex = senderPubkeyHex,
            recipientPubkeyHex = recipientPubkeyHex,
            ownWalletAddress = ownWalletAddress,
            api = api,
            onReachabilityError = onReachabilityError
        )
        return (result as? DirectChatPaymentCheckResult.Verified)?.verifiedAmountSompi
    }

    suspend fun verifyIncomingAgainstOwnAddressDetailed(
        payload: ChatPaymentTagPayload,
        senderPubkeyHex: String,
        recipientPubkeyHex: String,
        ownWalletAddress: String?,
        api: KaspaApi,
        onReachabilityError: ((Throwable) -> Unit)? = null
    ): DirectChatPaymentCheckResult {
        if (!isLocallyValidForVerification(payload, senderPubkeyHex, recipientPubkeyHex, ownWalletAddress)) {
            return DirectChatPaymentCheckResult.Unresolved
        }
        val ownAddr = ownWalletAddress!!.trim().lowercase()
        if (!KaspaAddress.isValid(ownAddr)) return DirectChatPaymentCheckResult.Unresolved
        val (ownVersion, _) = runCatching { KaspaAddress.decode(ownAddr) }.getOrNull()
            ?: return DirectChatPaymentCheckResult.Unresolved
        if (ownVersion.toInt() != 0) return DirectChatPaymentCheckResult.Unresolved
        val cleanSender = senderPubkeyHex.trim().lowercase()
        val cleanRecipient = recipientPubkeyHex.trim().lowercase()
        val cleanSig = payload.kaspaSigHex!!.trim().lowercase()

        val tx = try {
            api.getTransaction(payload.txId)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            onReachabilityError?.invoke(e)
            return DirectChatPaymentCheckResult.Unresolved
        } ?: return DirectChatPaymentCheckResult.NotFound

        @Suppress("USELESS_CAST")
        val returnedId = (tx.transactionId as String?)?.trim()
        if (returnedId.isNullOrEmpty() || !returnedId.equals(payload.txId, ignoreCase = true)) {
            return DirectChatPaymentCheckResult.Unresolved
        }
        if (tx.isAccepted != true) return DirectChatPaymentCheckResult.Unresolved
        val paid = KaspaTipReceiptVerifier.sumOutputsToAddress(tx, ownAddr)
        if (paid < payload.amountSompi) return DirectChatPaymentCheckResult.Refuted
        if (!verifyPayerSignature(tx, cleanSender, cleanRecipient, payload.txId, cleanSig)) {
            @Suppress("UNCHECKED_CAST")
            val txInputs = (tx.inputs as List<TransactionInput?>?).orEmpty()
            val inputsResolved = !tx.isCoinbase &&
                txInputs.isNotEmpty() &&
                txInputs.all { !it?.previousOutpointAddress.isNullOrBlank() }
            return if (inputsResolved || tx.isCoinbase) {
                DirectChatPaymentCheckResult.Refuted
            } else {
                DirectChatPaymentCheckResult.Unresolved
            }
        }
        return DirectChatPaymentCheckResult.Verified(minOf(payload.amountSompi, paid))
    }
}
