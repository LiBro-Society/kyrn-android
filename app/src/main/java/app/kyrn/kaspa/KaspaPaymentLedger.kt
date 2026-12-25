package app.kyrn.kaspa

import app.kyrn.kaspa.core.UtxoEntry

open class KaspaPaymentLedger(
    private val db: KaspaDatabase,
    private val nowMs: () -> Long = System::currentTimeMillis
) {
    open fun create(rec: PaymentRecord): PaymentRecord {
        val norm = normalize(rec)
        if (norm.status == PaymentStatus.FAILED || norm.status == PaymentStatus.EXPIRED) {
            requireNotNull(norm.endReason) { "endReason is required for terminal status ${norm.status}" }
        } else {
            require(norm.endReason == null) { "endReason must be null for active status ${norm.status}" }
        }
        val acceptedAt = norm.acceptedAtMs ?: if (norm.status == PaymentStatus.ACCEPTED || norm.status == PaymentStatus.CONFIRMED) {
            norm.updatedAtMs
        } else {
            null
        }
        val clean = norm.copy(acceptedAtMs = acceptedAt)
        return db.runInLedgerTransaction {
            val existing = db.getPaymentByTxIdInTransaction(clean.txId)
            if (existing != null) {
                check(existing.status == PaymentStatus.FAILED || existing.status == PaymentStatus.EXPIRED) {
                    "Payment ${clean.txId} already exists in active status ${existing.status}"
                }
                val merged = clean.copy(
                    leftPhoneAtMs = existing.leftPhoneAtMs ?: clean.leftPhoneAtMs,
                    handedOffAtMs = existing.handedOffAtMs ?: clean.handedOffAtMs,
                    relayVerifiedAtMs = null,
                    relayRefuted = false
                )
                db.replacePaymentInTransaction(merged)
                merged
            } else {
                db.insertPaymentInTransaction(clean)
                clean
            }
        }
    }

    open fun transition(
        txId: String,
        to: PaymentStatus,
        reason: PaymentEndReason? = null,
        edit: (PaymentRecord) -> PaymentRecord = { it }
    ): PaymentRecord {
        val cleanTx = txId.trim().lowercase()
        return db.runInLedgerTransaction {
            val existing = db.getPaymentByTxIdInTransaction(cleanTx)
                ?: throw IllegalStateException("Payment $cleanTx not found")
            if (!KaspaPaymentLifecycle.canTransition(existing.status, to, existing.endReason)) {
                throw IllegalStateException(
                    "Invalid payment transition ${existing.status} (reason=${existing.endReason}) -> $to for $cleanTx"
                )
            }
            val resolvedReason = when {
                to == PaymentStatus.FAILED || to == PaymentStatus.EXPIRED -> {
                    if (existing.status == to && existing.endReason != null) {
                        if (reason != null && reason != existing.endReason) {
                            throw IllegalStateException(
                                "Cannot change terminal endReason from ${existing.endReason} to $reason on $to for $cleanTx"
                            )
                        }
                        existing.endReason
                    } else {
                        reason ?: throw IllegalArgumentException("endReason is required when transitioning to $to")
                    }
                }
                else -> {
                    require(reason == null) { "endReason must be null for non-terminal status $to" }
                    null
                }
            }

            val edited = edit(existing)
            val now = nowMs()
            val nextAcceptedAt = existing.acceptedAtMs ?: if (to == PaymentStatus.ACCEPTED || to == PaymentStatus.CONFIRMED) {
                edited.acceptedAtMs ?: if (edited.updatedAtMs != existing.updatedAtMs) edited.updatedAtMs else now
            } else {
                null
            }
            val nextRawTx = if (
                to == PaymentStatus.ACCEPTED ||
                to == PaymentStatus.CONFIRMED ||
                to == PaymentStatus.FAILED ||
                to == PaymentStatus.EXPIRED
            ) {
                null
            } else {
                edited.rawTxJson
            }
            val nextRelayVerifiedAtMs: Long?
            val nextRelayRefuted: Boolean
            when (to) {
                PaymentStatus.CONFIRMED -> {
                    nextRelayVerifiedAtMs = null
                    nextRelayRefuted = false
                }
                PaymentStatus.ACCEPTED -> {
                    nextRelayVerifiedAtMs = if (existing.relayRefuted) null else existing.relayVerifiedAtMs
                    nextRelayRefuted = false
                }
                PaymentStatus.NOT_CONFIRMED, PaymentStatus.FAILED, PaymentStatus.EXPIRED -> {
                    nextRelayVerifiedAtMs = null
                    nextRelayRefuted = true
                }
                PaymentStatus.SIGNED_OFFLINE, PaymentStatus.SENT, PaymentStatus.OUTCOME_UNKNOWN -> {
                    nextRelayVerifiedAtMs = if (existing.relayRefuted) null else existing.relayVerifiedAtMs
                    nextRelayRefuted = existing.relayRefuted
                }
            }
            val next = edited.copy(
                id = existing.id,
                txId = existing.txId,
                fromAddress = existing.fromAddress,
                toAddress = existing.toAddress,
                status = to,
                endReason = resolvedReason,
                rawTxJson = nextRawTx,
                leftPhoneAtMs = existing.leftPhoneAtMs ?: edited.leftPhoneAtMs,
                handedOffAtMs = existing.handedOffAtMs ?: edited.handedOffAtMs,
                acceptedAtMs = nextAcceptedAt,
                changeUtxo = existing.changeUtxo ?: edited.changeUtxo,
                relayVerifiedAtMs = nextRelayVerifiedAtMs,
                relayRefuted = nextRelayRefuted
            )
            db.replacePaymentInTransaction(next)
            next
        }
    }

    open fun markLeftPhone(
        txId: String,
        atMs: Long = nowMs(),
        edit: (PaymentRecord) -> PaymentRecord = { it }
    ): PaymentRecord {
        val cleanTx = txId.trim().lowercase()
        return db.runInLedgerTransaction {
            val existing = db.getPaymentByTxIdInTransaction(cleanTx)
                ?: throw IllegalStateException("Payment $cleanTx not found")
            val edited = edit(existing)
            ensureEditedStatusTransition(existing, edited, cleanTx)
            val next = edited.copy(
                id = existing.id,
                txId = existing.txId,
                fromAddress = existing.fromAddress,
                toAddress = existing.toAddress,
                leftPhoneAtMs = existing.leftPhoneAtMs ?: atMs,
                broadcastAtMs = existing.broadcastAtMs ?: atMs,
                updatedAtMs = maxOf(edited.updatedAtMs, atMs),
                relayVerifiedAtMs = existing.relayVerifiedAtMs,
                relayRefuted = existing.relayRefuted
            )
            db.replacePaymentInTransaction(next)
            next
        }
    }

    open fun clearLeftPhoneNeverConnected(
        txId: String,
        edit: (PaymentRecord) -> PaymentRecord = { it }
    ): PaymentRecord {
        val cleanTx = txId.trim().lowercase()
        return db.runInLedgerTransaction {
            val existing = db.getPaymentByTxIdInTransaction(cleanTx)
                ?: throw IllegalStateException("Payment $cleanTx not found")
            check(existing.handedOffAtMs == null) {
                "Cannot clear left_phone_at_ms after handoff for $cleanTx"
            }
            val edited = edit(existing)
            ensureEditedStatusTransition(existing, edited, cleanTx)
            val next = edited.copy(
                id = existing.id,
                txId = existing.txId,
                fromAddress = existing.fromAddress,
                toAddress = existing.toAddress,
                leftPhoneAtMs = null,
                broadcastAtMs = null,
                relayVerifiedAtMs = existing.relayVerifiedAtMs,
                relayRefuted = existing.relayRefuted
            )
            db.replacePaymentInTransaction(next)
            next
        }
    }

    open fun markHandedOff(txId: String, atMs: Long = nowMs()): PaymentRecord {
        val cleanTx = txId.trim().lowercase()
        return db.runInLedgerTransaction {
            val existing = db.getPaymentByTxIdInTransaction(cleanTx)
                ?: throw IllegalStateException("Payment $cleanTx not found")
            val next = existing.copy(
                handedOffAtMs = existing.handedOffAtMs ?: atMs,
                updatedAtMs = maxOf(existing.updatedAtMs, atMs)
            )
            db.replacePaymentInTransaction(next)
            next
        }
    }

    open fun markRelayVerified(txId: String, atMs: Long = nowMs()): PaymentRecord? {
        val cleanTx = txId.trim().lowercase()
        return db.runInLedgerTransaction {
            val existing = db.getPaymentByTxIdInTransaction(cleanTx) ?: return@runInLedgerTransaction null
            if (existing.relayRefuted) return@runInLedgerTransaction null
            if (existing.status != PaymentStatus.SIGNED_OFFLINE &&
                existing.status != PaymentStatus.SENT &&
                existing.status != PaymentStatus.OUTCOME_UNKNOWN
            ) {
                return@runInLedgerTransaction null
            }
            if (existing.relayVerifiedAtMs != null) {
                return@runInLedgerTransaction existing
            }
            val next = existing.copy(
                handedOffAtMs = existing.handedOffAtMs ?: atMs,
                relayVerifiedAtMs = atMs
            )
            db.replacePaymentInTransaction(next)
            next
        }
    }

    open fun revokeRelayVerification(txId: String): PaymentRecord? {
        val cleanTx = txId.trim().lowercase()
        return db.runInLedgerTransaction {
            val existing = db.getPaymentByTxIdInTransaction(cleanTx) ?: return@runInLedgerTransaction null
            if (existing.status == PaymentStatus.ACCEPTED || existing.status == PaymentStatus.CONFIRMED) {
                return@runInLedgerTransaction existing
            }
            if (existing.relayVerifiedAtMs == null && existing.relayRefuted) {
                return@runInLedgerTransaction existing
            }
            val next = existing.copy(
                relayVerifiedAtMs = null,
                relayRefuted = true
            )
            db.replacePaymentInTransaction(next)
            next
        }
    }

    fun getPaymentByTxId(txId: String): PaymentRecord? = db.getPaymentByTxId(txId)
    fun getPayments(limit: Int = 100): List<PaymentRecord> = db.getPayments(limit)
    fun getPaymentsForAddress(address: String, limit: Int = 100): List<PaymentRecord> = db.getPaymentsForAddress(address, limit)
    fun getPaymentsByStatus(vararg statuses: PaymentStatus): List<PaymentRecord> = db.getPaymentsByStatus(*statuses)

    internal fun putForTests(rec: PaymentRecord): PaymentRecord {
        val norm = normalize(rec)
        val acceptedAt = norm.acceptedAtMs ?: if (norm.status == PaymentStatus.ACCEPTED || norm.status == PaymentStatus.CONFIRMED) {
            norm.updatedAtMs
        } else {
            null
        }
        val clean = norm.copy(acceptedAtMs = acceptedAt)
        db.runInLedgerTransaction {
            db.replacePaymentInTransaction(clean)
        }
        return clean
    }

    private fun ensureEditedStatusTransition(
        existing: PaymentRecord,
        edited: PaymentRecord,
        cleanTx: String
    ) {
        if (edited.status != existing.status &&
            !KaspaPaymentLifecycle.canTransition(existing.status, edited.status, existing.endReason)
        ) {
            throw IllegalStateException(
                "Invalid payment transition ${existing.status} (reason=${existing.endReason}) -> ${edited.status} for $cleanTx"
            )
        }
    }

    private fun normalize(rec: PaymentRecord): PaymentRecord = rec.copy(
        txId = rec.txId.trim().lowercase(),
        fromAddress = rec.fromAddress.trim().lowercase(),
        toAddress = rec.toAddress.trim().lowercase(),
        inputOutpoints = rec.inputOutpoints.map { it.trim().lowercase() }
    )

    companion object {
        fun heldInputKeysFromRows(rows: List<PaymentRecord>): Set<String> =
            rows.asSequence()
                .filter { it.status != PaymentStatus.FAILED && it.status != PaymentStatus.EXPIRED }
                .flatMap { it.inputOutpoints.asSequence() }
                .map { it.trim().lowercase() }
                .filter { it.isNotEmpty() }
                .toSet()

        fun pendingChangeFromRows(
            rows: List<PaymentRecord>,
            liveOrCachedKeys: Set<String>,
            heldKeys: Set<String>,
            nowMs: Long
        ): List<UtxoEntry> {
            val out = mutableListOf<UtxoEntry>()
            val seen = HashSet<String>()
            for (rec in rows) {
                val eligible = when (rec.status) {
                    PaymentStatus.SIGNED_OFFLINE,
                    PaymentStatus.SENT,
                    PaymentStatus.OUTCOME_UNKNOWN -> true
                    PaymentStatus.ACCEPTED,
                    PaymentStatus.CONFIRMED -> {
                        val accAt = rec.acceptedAtMs ?: rec.updatedAtMs
                        nowMs - accAt <= KaspaWalletEngine.CONFIRMED_PARENT_GRACE_MS
                    }
                    PaymentStatus.NOT_CONFIRMED,
                    PaymentStatus.FAILED,
                    PaymentStatus.EXPIRED -> false
                }
                if (!eligible) continue
                val change = rec.changeUtxo ?: continue
                val key = KaspaWalletEngine.outpointKey(change.outpoint)
                if (key in liveOrCachedKeys) continue
                if (key in heldKeys) continue
                if (seen.add(key)) {
                    out += change
                }
            }
            return out
        }
    }
}
