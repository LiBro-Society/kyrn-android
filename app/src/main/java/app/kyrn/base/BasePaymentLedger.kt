package app.kyrn.base

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import app.kyrn.wallet.AssetAmount
import app.kyrn.wallet.AssetId
import java.math.BigInteger
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

enum class BasePaymentStatus(val label: String) {
    SUBMITTING("Sending, checking"),
    PENDING("Pending"),
    CONFIRMED("Confirmed"),
    REPLACED("Replaced"),
    DROPPED("Dropped"),
    FAILED("Failed");

    val isOpen: Boolean
        get() = this == SUBMITTING || this == PENDING

    val isTerminal: Boolean
        get() = !isOpen
}

object BasePaymentLabels {
    const val CANCELLED_LABEL: String = "Cancelled"

    fun statusLabel(
        record: BasePaymentRecord,
        ledgerRowsAtNonce: Collection<BasePaymentRecord>
    ): String {
        if (record.status == BasePaymentStatus.REPLACED &&
            record.kind != BaseSendKind.CANCEL &&
            record.replacedByTxHash != null
        ) {
            val winner = ledgerRowsAtNonce.firstOrNull { row ->
                row.txHash.equals(record.replacedByTxHash, ignoreCase = true) &&
                    row.fromAddr.equals(record.fromAddr, ignoreCase = true) &&
                    row.nonce == record.nonce
            }
            if (winner != null &&
                winner.kind == BaseSendKind.CANCEL &&
                winner.status == BasePaymentStatus.CONFIRMED
            ) {
                return CANCELLED_LABEL
            }
        }
        return record.status.label
    }
}

sealed class BaseCancelEligibility {
    data object Eligible : BaseCancelEligibility()
    data class Ineligible(val message: String) : BaseCancelEligibility()
}

object BaseCancelPolicy {
    const val PAYMENT_NOT_FOUND_MESSAGE: String = "Payment not found."
    const val NOT_OWN_PAYMENT_MESSAGE: String = "This payment does not belong to the current wallet."
    const val CANNOT_CANCEL_A_CANCEL_MESSAGE: String = "A cancel transaction cannot be cancelled."
    const val ALREADY_CONFIRMED_OR_REPLACED_MESSAGE: String =
        "This payment is already confirmed or replaced."
    const val ALREADY_FAILED_MESSAGE: String =
        "This payment already failed and does not need to be cancelled."
    const val NEVER_BROADCAST_MESSAGE: String =
        "This payment was never sent, so there is nothing to cancel."
    const val CANCEL_ALREADY_OPEN_MESSAGE: String =
        "A cancel is already being sent for this payment."
    const val NONCE_ALREADY_USED_MESSAGE: String =
        "This payment's nonce was already used on-chain."

    fun evaluateLocal(
        record: BasePaymentRecord,
        currentAddress: String?,
        siblingsAtNonce: Collection<BasePaymentRecord>
    ): BaseCancelEligibility {
        val normCurrent = currentAddress?.let(Eip55::normalize)
            ?: return BaseCancelEligibility.Ineligible(NOT_OWN_PAYMENT_MESSAGE)
        if (!record.fromAddr.equals(normCurrent, ignoreCase = true)) {
            return BaseCancelEligibility.Ineligible(NOT_OWN_PAYMENT_MESSAGE)
        }
        if (record.kind == BaseSendKind.CANCEL) {
            return BaseCancelEligibility.Ineligible(CANNOT_CANCEL_A_CANCEL_MESSAGE)
        }

        val sameNonce = siblingsAtNonce.filter {
            it.fromAddr.equals(record.fromAddr, ignoreCase = true) && it.nonce == record.nonce
        }

        when (record.status) {
            BasePaymentStatus.CONFIRMED,
            BasePaymentStatus.REPLACED ->
                return BaseCancelEligibility.Ineligible(ALREADY_CONFIRMED_OR_REPLACED_MESSAGE)

            BasePaymentStatus.FAILED ->
                return BaseCancelEligibility.Ineligible(
                    if (record.feeSpent) ALREADY_CONFIRMED_OR_REPLACED_MESSAGE else ALREADY_FAILED_MESSAGE
                )

            BasePaymentStatus.SUBMITTING,
            BasePaymentStatus.PENDING -> {
                if (!record.everBroadcast) {
                    return BaseCancelEligibility.Ineligible(NEVER_BROADCAST_MESSAGE)
                }
            }

            BasePaymentStatus.DROPPED -> {
                if (sameNonce.any { it.isMined || it.status == BasePaymentStatus.REPLACED }) {
                    return BaseCancelEligibility.Ineligible(ALREADY_CONFIRMED_OR_REPLACED_MESSAGE)
                }
            }
        }

        if (sameNonce.any { it.isMined || it.status == BasePaymentStatus.REPLACED }) {
            return BaseCancelEligibility.Ineligible(ALREADY_CONFIRMED_OR_REPLACED_MESSAGE)
        }
        if (sameNonce.any { it.kind == BaseSendKind.CANCEL && it.status.isOpen }) {
            return BaseCancelEligibility.Ineligible(CANCEL_ALREADY_OPEN_MESSAGE)
        }
        return BaseCancelEligibility.Eligible
    }

    fun canOfferCancel(
        record: BasePaymentRecord,
        currentAddress: String?,
        siblingsAtNonce: Collection<BasePaymentRecord>
    ): Boolean = evaluateLocal(record, currentAddress, siblingsAtNonce) is BaseCancelEligibility.Eligible
}

class BaseLedgerDuplicateTxException(
    val existing: BasePaymentRecord,
    message: String
) : IllegalStateException(message)

class BaseLedgerNonceConflictException(
    val nonce: BigInteger,
    message: String
) : IllegalStateException(message)

class BaseDatabaseClosedException(
    message: String = "Base database closed for wipe"
) : IllegalStateException(message)

data class BaseNoncePassedResult(
    val replaced: Boolean,
    val rows: List<BasePaymentRecord>
)

data class BasePaymentRecord(
    val txHash: String,
    val chainId: Long = BaseConstants.CHAIN_ID,
    val asset: AssetId,
    val kind: BaseSendKind,
    val nonce: BigInteger,
    val rawTxHex: String,
    val fromAddr: String,
    val toAddr: String,
    val amountUnits: BigInteger,
    val gasLimit: BigInteger,
    val maxFeePerGas: BigInteger,
    val maxPriorityFeePerGas: BigInteger,
    val l1FeeCeilingWei: BigInteger,
    val maxFeeWei: BigInteger,
    val status: BasePaymentStatus,
    val statusDetail: String? = null,
    val replacedByTxHash: String? = null,
    val peerPubkey: String? = null,
    val postId: String? = null,
    val feeSpent: Boolean = false,
    val unknownSinceMs: Long? = null,
    val rebroadcastCount: Int = 0,
    val belowBaseFeeSinceMs: Long? = null,
    val createdAtMs: Long,
    val updatedAtMs: Long = createdAtMs,
    val everBroadcast: Boolean = false,
    val noncePassedSinceMs: Long? = null,
    val noncePassedChecks: Int = 0,
    val underpricedMaxFeePerGas: BigInteger? = null,
    val underpricedPriorityFeePerGas: BigInteger? = null,
    val cancelOfTxHash: String? = null
) {
    init {
        require(BaseRpcClient.parseStrictHash32(txHash) == txHash) {
            "txHash must be a canonical lowercase 0x-prefixed 32-byte hash"
        }
        require(chainId == BaseConstants.CHAIN_ID) {
            "Unsupported chainId: $chainId (expected ${BaseConstants.CHAIN_ID})"
        }
        require(asset == AssetId.USDC_BASE || asset == AssetId.ETH_BASE) {
            "BasePaymentRecord only supports USDC_BASE and ETH_BASE, got ${asset.wireId}"
        }
        require(nonce >= BigInteger.ZERO) { "nonce must be non-negative" }
        require(BaseRpcClient.parseStrictHexData(rawTxHex) == rawTxHex && rawTxHex.length > 2) {
            "rawTxHex must be non-empty lowercase 0x-prefixed hex bytes"
        }
        require(Eip55.normalize(fromAddr) == fromAddr && !Eip55.isZeroAddress(fromAddr)) {
            "fromAddr must be a non-zero EIP-55 checksummed address"
        }
        require(Eip55.normalize(toAddr) == toAddr && !Eip55.isZeroAddress(toAddr)) {
            "toAddr must be a non-zero EIP-55 checksummed address"
        }
        when (kind) {
            BaseSendKind.CANCEL -> {
                require(asset == AssetId.ETH_BASE) {
                    "CANCEL payment must use ETH_BASE, got ${asset.wireId}"
                }
                require(amountUnits == BigInteger.ZERO) {
                    "CANCEL payment amountUnits must be zero"
                }
                require(toAddr == fromAddr) {
                    "CANCEL payment toAddr must equal fromAddr"
                }
                require(
                    cancelOfTxHash != null &&
                        BaseRpcClient.parseStrictHash32(cancelOfTxHash) == cancelOfTxHash
                ) {
                    "CANCEL payment cancelOfTxHash must be a canonical lowercase 0x-prefixed 32-byte hash"
                }
                require(cancelOfTxHash != txHash) {
                    "cancelOfTxHash cannot reference the same txHash"
                }
            }

            BaseSendKind.SEND,
            BaseSendKind.TIP,
            BaseSendKind.CHAT_PAY -> {
                require(amountUnits > BigInteger.ZERO && amountUnits <= BaseConstants.MAX_UINT256) {
                    "amountUnits must be strictly positive and fit in uint256"
                }
                require(cancelOfTxHash == null) {
                    "Non-CANCEL payment cannot set cancelOfTxHash"
                }
            }
        }
        require(gasLimit > BigInteger.ZERO) { "gasLimit must be positive" }
        require(maxFeePerGas > BigInteger.ZERO) { "maxFeePerGas must be positive" }
        require(maxPriorityFeePerGas >= BigInteger.ZERO && maxPriorityFeePerGas <= maxFeePerGas) {
            "maxPriorityFeePerGas must be in 0..maxFeePerGas"
        }
        require(l1FeeCeilingWei >= BigInteger.ZERO) { "l1FeeCeilingWei must be non-negative" }
        val expectedMaxFee = gasLimit.multiply(maxFeePerGas).add(l1FeeCeilingWei)
        require(maxFeeWei == expectedMaxFee) {
            "maxFeeWei ($maxFeeWei) must equal gasLimit * maxFeePerGas + l1FeeCeilingWei ($expectedMaxFee)"
        }
        if (replacedByTxHash != null) {
            require(BaseRpcClient.parseStrictHash32(replacedByTxHash) == replacedByTxHash) {
                "replacedByTxHash must be a canonical lowercase 0x-prefixed 32-byte hash"
            }
            require(replacedByTxHash != txHash) {
                "replacedByTxHash cannot reference the same txHash"
            }
        }
        require(rebroadcastCount >= 0) { "rebroadcastCount must be non-negative" }
        require(noncePassedChecks >= 0) { "noncePassedChecks must be non-negative" }
        if (underpricedMaxFeePerGas != null) {
            require(underpricedMaxFeePerGas > BigInteger.ZERO) {
                "underpricedMaxFeePerGas must be positive"
            }
        }
        if (underpricedPriorityFeePerGas != null) {
            require(underpricedPriorityFeePerGas >= BigInteger.ZERO) {
                "underpricedPriorityFeePerGas must be non-negative"
            }
        }
        if (underpricedMaxFeePerGas != null && underpricedPriorityFeePerGas != null) {
            require(underpricedPriorityFeePerGas <= underpricedMaxFeePerGas) {
                "underpricedPriorityFeePerGas must not exceed underpricedMaxFeePerGas"
            }
        }
        if (status.isOpen) {
            require(!feeSpent) { "Open payment cannot mark feeSpent=true" }
        }
    }

    val isMined: Boolean
        get() = status == BasePaymentStatus.CONFIRMED || (status == BasePaymentStatus.FAILED && feeSpent)

    val consumesOrReservesNonce: Boolean
        get() = status.isOpen || isMined

    val amount: AssetAmount
        get() = AssetAmount(asset, amountUnits)

    val maxFee: AssetAmount
        get() = AssetAmount(AssetId.ETH_BASE, maxFeeWei)

    fun rawTxBytes(): ByteArray = BasePaymentLedger.decodeHexBytes(rawTxHex)
}

data class BasePendingCommitments(
    val pendingUsdcUnits: BigInteger = BigInteger.ZERO,
    val pendingEthPrincipalWei: BigInteger = BigInteger.ZERO,
    val pendingEthFeeWei: BigInteger = BigInteger.ZERO
) {
    val totalPendingEthWei: BigInteger
        get() = pendingEthPrincipalWei.add(pendingEthFeeWei)

    val pendingUsdc: AssetAmount
        get() = AssetAmount(AssetId.USDC_BASE, pendingUsdcUnits)

    val pendingEthPrincipal: AssetAmount
        get() = AssetAmount(AssetId.ETH_BASE, pendingEthPrincipalWei)

    val pendingEthFee: AssetAmount
        get() = AssetAmount(AssetId.ETH_BASE, pendingEthFeeWei)

    val totalPendingEth: AssetAmount
        get() = AssetAmount(AssetId.ETH_BASE, totalPendingEthWei)
}

data class VerifiedBaseTipReceiptCache(
    val eventId: String,
    val txId: String,
    val asset: AssetId,
    val chainId: Long = BaseConstants.CHAIN_ID,
    val postId: String,
    val recipientPubkey: String,
    val recipientAddress: String,
    val amountUnits: BigInteger,
    val verified: Boolean,
    val checkedAtMs: Long,
    val evmFrom: String? = null,
    val senderVerified: Boolean = false
)

data class VerifiedBaseChatPaymentClaim(
    val txId: String,
    val asset: AssetId,
    val amountUnits: BigInteger,
    val senderPubkey: String,
    val messageId: String,
    val checkedAtMs: Long,
    val ownerAddress: String
)

open class BaseDatabase protected constructor(
    context: Context,
    inMemory: Boolean,
    dbName: String? = if (inMemory) null else DB_NAME
) : SQLiteOpenHelper(
    context,
    dbName,
    null,
    DB_VERSION
) {
    internal val lock = Any()
    private val appContext: Context = context.applicationContext ?: context
    private val isInMemory: Boolean = inMemory || dbName == null
    private val backingDbName: String? = if (inMemory) null else dbName
    @Volatile
    private var closedForWipe: Boolean = false

    val isClosedForWipe: Boolean
        get() = synchronized(lock) { closedForWipe }

    internal fun closeForWipe() = synchronized(lock) {
        closedForWipe = true
        close()
    }

    internal fun isClosedOrAbsent(): Boolean = synchronized(lock) {
        if (closedForWipe) return@synchronized true
        if (isInMemory) return@synchronized false
        val name = backingDbName ?: return@synchronized false
        !appContext.getDatabasePath(name).exists()
    }

    override fun getReadableDatabase(): SQLiteDatabase = synchronized(lock) {
        if (closedForWipe) {
            throw BaseDatabaseClosedException()
        }
        super.getReadableDatabase()
    }

    override fun getWritableDatabase(): SQLiteDatabase = synchronized(lock) {
        if (closedForWipe) {
            throw BaseDatabaseClosedException()
        }
        super.getWritableDatabase()
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE $TABLE_PAYMENTS (
                tx_hash TEXT PRIMARY KEY,
                chain_id INTEGER NOT NULL,
                asset TEXT NOT NULL,
                kind TEXT NOT NULL,
                nonce TEXT NOT NULL,
                raw_tx TEXT NOT NULL,
                from_addr TEXT NOT NULL,
                to_addr TEXT NOT NULL,
                amount_units TEXT NOT NULL,
                gas_limit TEXT NOT NULL,
                max_fee_per_gas TEXT NOT NULL,
                max_priority_fee_per_gas TEXT NOT NULL,
                l1_fee_ceiling_wei TEXT NOT NULL,
                max_fee_wei TEXT NOT NULL,
                status TEXT NOT NULL,
                status_detail TEXT,
                replaced_by_tx_hash TEXT,
                peer_pubkey TEXT,
                post_id TEXT,
                fee_spent INTEGER NOT NULL DEFAULT 0,
                unknown_since_ms INTEGER,
                rebroadcast_count INTEGER NOT NULL DEFAULT 0,
                below_base_fee_since_ms INTEGER,
                created_at_ms INTEGER NOT NULL,
                updated_at_ms INTEGER NOT NULL,
                ever_broadcast INTEGER NOT NULL DEFAULT 0,
                nonce_passed_since_ms INTEGER,
                nonce_passed_checks INTEGER NOT NULL DEFAULT 0,
                underpriced_max_fee_per_gas TEXT,
                underpriced_priority_fee_per_gas TEXT,
                cancel_of_tx_hash TEXT
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_base_payments_from_status ON $TABLE_PAYMENTS(from_addr, status)")
        db.execSQL("CREATE INDEX idx_base_payments_from_nonce ON $TABLE_PAYMENTS(from_addr, nonce)")
        db.execSQL("CREATE INDEX idx_base_payments_created ON $TABLE_PAYMENTS(created_at_ms DESC)")
        createVerifiedTipReceiptsTable(db)
        createVerifiedChatPaymentsTable(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            createVerifiedTipReceiptsTable(db)
        }
        if (oldVersion < 3) {
            migratePaymentsV2ToV3(db)
        }
        if (oldVersion < 4) {
            createVerifiedChatPaymentsTable(db)
            db.execSQL("DELETE FROM $TABLE_VERIFIED_TIP_RECEIPTS WHERE sender_verified = 0")
        }
        if (oldVersion < 5) {
            db.execSQL("ALTER TABLE $TABLE_PAYMENTS ADD COLUMN cancel_of_tx_hash TEXT")
        }
    }

    private fun migratePaymentsV2ToV3(db: SQLiteDatabase) {
        db.execSQL("ALTER TABLE $TABLE_PAYMENTS ADD COLUMN ever_broadcast INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE $TABLE_PAYMENTS ADD COLUMN nonce_passed_since_ms INTEGER")
        db.execSQL("ALTER TABLE $TABLE_PAYMENTS ADD COLUMN nonce_passed_checks INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE $TABLE_PAYMENTS ADD COLUMN underpriced_max_fee_per_gas TEXT")
        db.execSQL("ALTER TABLE $TABLE_PAYMENTS ADD COLUMN underpriced_priority_fee_per_gas TEXT")
        db.execSQL(
            "UPDATE $TABLE_PAYMENTS SET ever_broadcast = 1 WHERE status IN ('SUBMITTING', 'PENDING')"
        )
    }

    private fun createVerifiedTipReceiptsTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_VERIFIED_TIP_RECEIPTS (
                event_id TEXT PRIMARY KEY,
                tx_id TEXT NOT NULL,
                asset TEXT NOT NULL,
                chain_id INTEGER NOT NULL,
                post_id TEXT NOT NULL,
                recipient_pubkey TEXT NOT NULL,
                recipient_address TEXT NOT NULL,
                amount_units TEXT NOT NULL,
                verified INTEGER NOT NULL,
                checked_at_ms INTEGER NOT NULL,
                evm_from TEXT,
                sender_verified INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS idx_verified_base_tip_tx_verified " +
                "ON $TABLE_VERIFIED_TIP_RECEIPTS(tx_id, verified)"
        )
        db.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS idx_verified_base_tip_unique_tx " +
                "ON $TABLE_VERIFIED_TIP_RECEIPTS(tx_id) WHERE verified = 1"
        )
    }

    private fun createVerifiedChatPaymentsTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_VERIFIED_CHAT_PAYMENTS (
                tx_id TEXT PRIMARY KEY NOT NULL,
                asset TEXT NOT NULL,
                amount_units TEXT NOT NULL,
                sender_pubkey TEXT NOT NULL,
                message_id TEXT NOT NULL,
                checked_at_ms INTEGER NOT NULL,
                owner_address TEXT NOT NULL
            )
            """.trimIndent()
        )
    }

    internal fun <T> runInTransaction(block: () -> T): T = synchronized(lock) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val result = block()
            db.setTransactionSuccessful()
            result
        } finally {
            db.endTransaction()
        }
    }

    internal fun insertPaymentInTransaction(record: BasePaymentRecord): Long =
        writableDatabase.insertOrThrow(TABLE_PAYMENTS, null, paymentContentValues(record))

    internal fun updatePaymentInTransaction(record: BasePaymentRecord): Int =
        writableDatabase.update(
            TABLE_PAYMENTS,
            paymentContentValues(record),
            "tx_hash = ?",
            arrayOf(record.txHash)
        )

    internal fun getPaymentByTxHashInTransaction(txHash: String): BasePaymentRecord? {
        val clean = BaseRpcClient.parseStrictHash32(txHash) ?: return null
        return readableDatabase.rawQuery(
            "SELECT * FROM $TABLE_PAYMENTS WHERE tx_hash = ? LIMIT 1",
            arrayOf(clean)
        ).use { c -> if (c.moveToFirst()) readPayment(c) else null }
    }

    internal fun getOpenPaymentsForAddressInTransaction(address: String): List<BasePaymentRecord> {
        val norm = Eip55.normalize(address) ?: return emptyList()
        val out = mutableListOf<BasePaymentRecord>()
        readableDatabase.rawQuery(
            """
            SELECT * FROM $TABLE_PAYMENTS
            WHERE LOWER(from_addr) = ? AND status IN ('SUBMITTING', 'PENDING')
            ORDER BY created_at_ms ASC, tx_hash ASC
            """.trimIndent(),
            arrayOf(norm.lowercase(Locale.ROOT))
        ).use { c ->
            while (c.moveToNext()) out += readPayment(c)
        }
        return out
    }

    internal fun getOpenPaymentsForNonceInTransaction(
        address: String,
        nonce: BigInteger
    ): List<BasePaymentRecord> {
        val norm = Eip55.normalize(address) ?: return emptyList()
        val out = mutableListOf<BasePaymentRecord>()
        readableDatabase.rawQuery(
            """
            SELECT * FROM $TABLE_PAYMENTS
            WHERE LOWER(from_addr) = ? AND nonce = ? AND status IN ('SUBMITTING', 'PENDING')
            ORDER BY created_at_ms ASC, tx_hash ASC
            """.trimIndent(),
            arrayOf(norm.lowercase(Locale.ROOT), nonce.toString())
        ).use { c ->
            while (c.moveToNext()) out += readPayment(c)
        }
        return out
    }

    internal fun getOpenOrDroppedPaymentsForNonceInTransaction(
        address: String,
        nonce: BigInteger
    ): List<BasePaymentRecord> {
        val norm = Eip55.normalize(address) ?: return emptyList()
        val out = mutableListOf<BasePaymentRecord>()
        readableDatabase.rawQuery(
            """
            SELECT * FROM $TABLE_PAYMENTS
            WHERE LOWER(from_addr) = ? AND nonce = ? AND status IN ('SUBMITTING', 'PENDING', 'DROPPED')
            ORDER BY created_at_ms ASC, tx_hash ASC
            """.trimIndent(),
            arrayOf(norm.lowercase(Locale.ROOT), nonce.toString())
        ).use { c ->
            while (c.moveToNext()) out += readPayment(c)
        }
        return out
    }

    internal fun getReplaceableSiblingsForNonceInTransaction(
        address: String,
        nonce: BigInteger
    ): List<BasePaymentRecord> {
        val norm = Eip55.normalize(address) ?: return emptyList()
        val out = mutableListOf<BasePaymentRecord>()
        readableDatabase.rawQuery(
            """
            SELECT * FROM $TABLE_PAYMENTS
            WHERE LOWER(from_addr) = ? AND nonce = ?
              AND (status IN ('SUBMITTING', 'PENDING', 'DROPPED')
                   OR (status = 'REPLACED' AND status_detail = ?))
            ORDER BY created_at_ms ASC, tx_hash ASC
            """.trimIndent(),
            arrayOf(
                norm.lowercase(Locale.ROOT),
                nonce.toString(),
                BaseWalletEngine.EXTERNAL_REPLACEMENT_DETAIL
            )
        ).use { c ->
            while (c.moveToNext()) out += readPayment(c)
        }
        return out
    }

    internal fun getPaymentsForNonceInTransaction(
        address: String,
        nonce: BigInteger
    ): List<BasePaymentRecord> {
        val norm = Eip55.normalize(address) ?: return emptyList()
        val out = mutableListOf<BasePaymentRecord>()
        readableDatabase.rawQuery(
            """
            SELECT * FROM $TABLE_PAYMENTS
            WHERE LOWER(from_addr) = ? AND nonce = ?
            ORDER BY created_at_ms ASC, tx_hash ASC
            """.trimIndent(),
            arrayOf(norm.lowercase(Locale.ROOT), nonce.toString())
        ).use { c ->
            while (c.moveToNext()) out += readPayment(c)
        }
        return out
    }

    internal fun getHighestOpenOrMinedNonceExcludingInTransaction(
        address: String,
        excludeTxHash: String
    ): BigInteger? {
        val norm = Eip55.normalize(address) ?: return null
        val cleanExclude = BaseRpcClient.parseStrictHash32(excludeTxHash)
            ?: return getHighestOpenOrMinedNonceInTransaction(address)
        var highest: BigInteger? = null
        readableDatabase.rawQuery(
            """
            SELECT nonce FROM $TABLE_PAYMENTS
            WHERE LOWER(from_addr) = ?
              AND tx_hash != ?
              AND (status IN ('SUBMITTING', 'PENDING', 'CONFIRMED')
                   OR (status = 'FAILED' AND fee_spent = 1))
            """.trimIndent(),
            arrayOf(norm.lowercase(Locale.ROOT), cleanExclude)
        ).use { c ->
            while (c.moveToNext()) {
                val n = parseStrictDecimalBigInteger(c.getString(0), "nonce")
                if (highest == null || n > highest) {
                    highest = n
                }
            }
        }
        return highest
    }

    internal fun getMinedPaymentsForNonceInTransaction(
        address: String,
        nonce: BigInteger
    ): List<BasePaymentRecord> {
        val norm = Eip55.normalize(address) ?: return emptyList()
        val out = mutableListOf<BasePaymentRecord>()
        readableDatabase.rawQuery(
            """
            SELECT * FROM $TABLE_PAYMENTS
            WHERE LOWER(from_addr) = ? AND nonce = ?
              AND (status = 'CONFIRMED' OR (status = 'FAILED' AND fee_spent = 1))
            ORDER BY created_at_ms ASC, tx_hash ASC
            """.trimIndent(),
            arrayOf(norm.lowercase(Locale.ROOT), nonce.toString())
        ).use { c ->
            while (c.moveToNext()) out += readPayment(c)
        }
        return out
    }

    internal fun getHighestOpenOrMinedNonceInTransaction(address: String): BigInteger? {
        val norm = Eip55.normalize(address) ?: return null
        var highest: BigInteger? = null
        readableDatabase.rawQuery(
            """
            SELECT nonce FROM $TABLE_PAYMENTS
            WHERE LOWER(from_addr) = ?
              AND (status IN ('SUBMITTING', 'PENDING', 'CONFIRMED')
                   OR (status = 'FAILED' AND fee_spent = 1))
            """.trimIndent(),
            arrayOf(norm.lowercase(Locale.ROOT))
        ).use { c ->
            while (c.moveToNext()) {
                val n = parseStrictDecimalBigInteger(c.getString(0), "nonce")
                if (highest == null || n > highest) {
                    highest = n
                }
            }
        }
        return highest
    }

    internal fun getUnresolvedDroppedPaymentsForAddressInTransaction(
        address: String,
        externalReplacedSinceMs: Long = Long.MAX_VALUE
    ): List<BasePaymentRecord> {
        val norm = Eip55.normalize(address) ?: return emptyList()
        val out = mutableListOf<BasePaymentRecord>()
        readableDatabase.rawQuery(
            """
            SELECT d.* FROM $TABLE_PAYMENTS d
            WHERE LOWER(d.from_addr) = ?
              AND (d.status = 'DROPPED'
                   OR (d.status = 'REPLACED' AND d.status_detail = ? AND d.updated_at_ms >= ?))
              AND NOT EXISTS (
                  SELECT 1 FROM $TABLE_PAYMENTS m
                  WHERE LOWER(m.from_addr) = LOWER(d.from_addr)
                    AND m.nonce = d.nonce
                    AND (m.status = 'CONFIRMED' OR (m.status = 'FAILED' AND m.fee_spent = 1))
              )
            ORDER BY d.created_at_ms ASC, d.tx_hash ASC
            """.trimIndent(),
            arrayOf(
                norm.lowercase(Locale.ROOT),
                BaseWalletEngine.EXTERNAL_REPLACEMENT_DETAIL,
                externalReplacedSinceMs.toString()
            )
        ).use { c ->
            while (c.moveToNext()) out += readPayment(c)
        }
        return out
    }

    fun getHighestOpenOrMinedNonce(address: String): BigInteger? = synchronized(lock) {
        getHighestOpenOrMinedNonceInTransaction(address)
    }

    fun getHighestOpenOrMinedNonceExcluding(address: String, excludeTxHash: String): BigInteger? =
        synchronized(lock) {
            getHighestOpenOrMinedNonceExcludingInTransaction(address, excludeTxHash)
        }

    fun getPaymentsForNonce(address: String, nonce: BigInteger): List<BasePaymentRecord> =
        synchronized(lock) {
            getPaymentsForNonceInTransaction(address, nonce)
        }

    fun getUnresolvedDroppedPaymentsForAddress(
        address: String,
        externalReplacedSinceMs: Long = Long.MAX_VALUE
    ): List<BasePaymentRecord> = synchronized(lock) {
        getUnresolvedDroppedPaymentsForAddressInTransaction(address, externalReplacedSinceMs)
    }

    fun getPaymentByTxHash(txHash: String): BasePaymentRecord? = synchronized(lock) {
        getPaymentByTxHashInTransaction(txHash)
    }

    fun getPaymentsForAddress(address: String, limit: Int = 200): List<BasePaymentRecord> = synchronized(lock) {
        val norm = Eip55.normalize(address) ?: return@synchronized emptyList()
        val capped = limit.coerceAtLeast(1)
        val out = mutableListOf<BasePaymentRecord>()
        readableDatabase.rawQuery(
            """
            SELECT * FROM $TABLE_PAYMENTS
            WHERE LOWER(from_addr) = ?
            ORDER BY created_at_ms DESC, updated_at_ms DESC, tx_hash ASC
            LIMIT ?
            """.trimIndent(),
            arrayOf(norm.lowercase(Locale.ROOT), capped.toString())
        ).use { c ->
            while (c.moveToNext()) out += readPayment(c)
        }
        out
    }

    fun getOpenPaymentsForAddress(address: String): List<BasePaymentRecord> = synchronized(lock) {
        getOpenPaymentsForAddressInTransaction(address)
    }

    fun getAllPayments(limit: Int = 200): List<BasePaymentRecord> = synchronized(lock) {
        val capped = limit.coerceAtLeast(1)
        val out = mutableListOf<BasePaymentRecord>()
        readableDatabase.rawQuery(
            "SELECT * FROM $TABLE_PAYMENTS ORDER BY created_at_ms DESC, updated_at_ms DESC, tx_hash ASC LIMIT ?",
            arrayOf(capped.toString())
        ).use { c ->
            while (c.moveToNext()) out += readPayment(c)
        }
        out
    }

    fun purgeOtherAddresses(keepAddress: String) = synchronized(lock) {
        val norm = Eip55.normalize(keepAddress) ?: return@synchronized
        val arg = arrayOf(norm.lowercase(Locale.ROOT))
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete(TABLE_PAYMENTS, "from_addr IS NULL OR LOWER(from_addr) != ?", arg)
            db.delete(TABLE_VERIFIED_CHAT_PAYMENTS, "LOWER(owner_address) != ?", arg)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun wipeAll() = synchronized(lock) {
        wipeGeneration.incrementAndGet()
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete(TABLE_PAYMENTS, null, null)
            db.delete(TABLE_VERIFIED_TIP_RECEIPTS, null, null)
            db.delete(TABLE_VERIFIED_CHAT_PAYMENTS, null, null)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        runCatching {
            db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
        }
    }

    internal enum class TipClaimIfCurrentResult {
        CLAIMED,
        ALREADY_CLAIMED,
        WIPED
    }

    internal fun putVerifiedTipReceiptIfCurrent(
        entry: VerifiedBaseTipReceiptCache,
        expectedWipeGeneration: Long,
        isCurrent: () -> Boolean = { true }
    ): Boolean {
        if (entry.verified) {
            return tryClaimVerifiedTipReceiptIfCurrent(entry, expectedWipeGeneration, isCurrent) ==
                TipClaimIfCurrentResult.CLAIMED
        }
        val cleanEventId = entry.eventId.trim().lowercase(Locale.ROOT)
        val cleanTxId = entry.txId.trim().lowercase(Locale.ROOT)
        return synchronized(lock) {
            if (closedForWipe) {
                throw BaseDatabaseClosedException()
            }
            if (wipeGeneration.get() != expectedWipeGeneration || !isCurrent()) {
                return@synchronized false
            }
            val db = writableDatabase
            db.beginTransaction()
            try {
                val alreadyVerified = db.rawQuery(
                    "SELECT 1 FROM $TABLE_VERIFIED_TIP_RECEIPTS WHERE event_id = ? AND verified = 1 LIMIT 1",
                    arrayOf(cleanEventId)
                ).use { it.moveToFirst() }
                if (!alreadyVerified) {
                    db.insertWithOnConflict(
                        TABLE_VERIFIED_TIP_RECEIPTS,
                        null,
                        verifiedTipContentValues(entry, cleanEventId, cleanTxId),
                        SQLiteDatabase.CONFLICT_REPLACE
                    )
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            true
        }
    }

    internal fun tryClaimVerifiedTipReceiptIfCurrent(
        entry: VerifiedBaseTipReceiptCache,
        expectedWipeGeneration: Long,
        isCurrent: () -> Boolean = { true }
    ): TipClaimIfCurrentResult {
        require(entry.verified) { "tryClaimVerifiedTipReceipt requires verified=true" }
        require(entry.chainId == BaseConstants.CHAIN_ID) { "Unsupported chainId: ${entry.chainId}" }
        require(entry.asset == AssetId.USDC_BASE || entry.asset == AssetId.ETH_BASE) {
            "Unsupported Base tip asset: ${entry.asset.wireId}"
        }
        val cleanEventId = entry.eventId.trim().lowercase(Locale.ROOT)
        val cleanTxId = entry.txId.trim().lowercase(Locale.ROOT)
        return synchronized(lock) {
            if (closedForWipe) {
                throw BaseDatabaseClosedException()
            }
            if (wipeGeneration.get() != expectedWipeGeneration || !isCurrent()) {
                return@synchronized TipClaimIfCurrentResult.WIPED
            }
            val db = writableDatabase
            db.beginTransaction()
            try {
                val existingEventId = db.rawQuery(
                    "SELECT event_id FROM $TABLE_VERIFIED_TIP_RECEIPTS WHERE tx_id = ? AND verified = 1 LIMIT 1",
                    arrayOf(cleanTxId)
                ).use { c -> if (c.moveToFirst()) c.getString(0) else null }
                if (existingEventId != null && existingEventId != cleanEventId) {
                    return@synchronized TipClaimIfCurrentResult.ALREADY_CLAIMED
                }
                db.insertWithOnConflict(
                    TABLE_VERIFIED_TIP_RECEIPTS,
                    null,
                    verifiedTipContentValues(entry, cleanEventId, cleanTxId),
                    SQLiteDatabase.CONFLICT_REPLACE
                )
                db.setTransactionSuccessful()
                TipClaimIfCurrentResult.CLAIMED
            } finally {
                db.endTransaction()
            }
        }
    }

    fun putVerifiedTipReceipt(entry: VerifiedBaseTipReceiptCache) {
        if (entry.verified) {
            tryClaimVerifiedTipReceipt(entry)
            return
        }
        val cleanEventId = entry.eventId.trim().lowercase(Locale.ROOT)
        val cleanTxId = entry.txId.trim().lowercase(Locale.ROOT)
        synchronized(lock) {
            val db = writableDatabase
            db.beginTransaction()
            try {
                val alreadyVerified = db.rawQuery(
                    "SELECT 1 FROM $TABLE_VERIFIED_TIP_RECEIPTS WHERE event_id = ? AND verified = 1 LIMIT 1",
                    arrayOf(cleanEventId)
                ).use { it.moveToFirst() }
                if (!alreadyVerified) {
                    db.insertWithOnConflict(
                        TABLE_VERIFIED_TIP_RECEIPTS,
                        null,
                        verifiedTipContentValues(entry, cleanEventId, cleanTxId),
                        SQLiteDatabase.CONFLICT_REPLACE
                    )
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    fun tryClaimVerifiedTipReceipt(entry: VerifiedBaseTipReceiptCache): Boolean {
        require(entry.verified) { "tryClaimVerifiedTipReceipt requires verified=true" }
        require(entry.chainId == BaseConstants.CHAIN_ID) { "Unsupported chainId: ${entry.chainId}" }
        require(entry.asset == AssetId.USDC_BASE || entry.asset == AssetId.ETH_BASE) {
            "Unsupported Base tip asset: ${entry.asset.wireId}"
        }
        val cleanEventId = entry.eventId.trim().lowercase(Locale.ROOT)
        val cleanTxId = entry.txId.trim().lowercase(Locale.ROOT)
        return synchronized(lock) {
            val db = writableDatabase
            db.beginTransaction()
            try {
                val existingEventId = db.rawQuery(
                    "SELECT event_id FROM $TABLE_VERIFIED_TIP_RECEIPTS WHERE tx_id = ? AND verified = 1 LIMIT 1",
                    arrayOf(cleanTxId)
                ).use { c -> if (c.moveToFirst()) c.getString(0) else null }
                if (existingEventId != null && existingEventId != cleanEventId) {
                    return@synchronized false
                }
                db.insertWithOnConflict(
                    TABLE_VERIFIED_TIP_RECEIPTS,
                    null,
                    verifiedTipContentValues(entry, cleanEventId, cleanTxId),
                    SQLiteDatabase.CONFLICT_REPLACE
                )
                db.setTransactionSuccessful()
                true
            } finally {
                db.endTransaction()
            }
        }
    }

    fun getVerifiedTipReceipt(eventId: String): VerifiedBaseTipReceiptCache? = synchronized(lock) {
        val cleanId = eventId.trim().lowercase(Locale.ROOT)
        if (cleanId.isEmpty()) return@synchronized null
        readableDatabase.rawQuery(
            "SELECT * FROM $TABLE_VERIFIED_TIP_RECEIPTS WHERE event_id = ? LIMIT 1",
            arrayOf(cleanId)
        ).use { c -> if (c.moveToFirst()) readVerifiedTipReceipt(c) else null }
    }

    fun getVerifiedTipReceiptByTxId(txId: String): VerifiedBaseTipReceiptCache? = synchronized(lock) {
        val cleanTx = txId.trim().lowercase(Locale.ROOT)
        if (cleanTx.isEmpty()) return@synchronized null
        readableDatabase.rawQuery(
            "SELECT * FROM $TABLE_VERIFIED_TIP_RECEIPTS WHERE tx_id = ? AND verified = 1 LIMIT 1",
            arrayOf(cleanTx)
        ).use { c -> if (c.moveToFirst()) readVerifiedTipReceipt(c) else null }
    }

    fun tryClaimVerifiedChatPayment(entry: VerifiedBaseChatPaymentClaim): Boolean =
        tryClaimVerifiedChatPaymentIfCurrent(entry, wipeGeneration.get()) == TipClaimIfCurrentResult.CLAIMED

    internal fun tryClaimVerifiedChatPaymentIfCurrent(
        entry: VerifiedBaseChatPaymentClaim,
        expectedWipeGeneration: Long,
        isCurrent: () -> Boolean = { true }
    ): TipClaimIfCurrentResult {
        val cleanTxId = BaseRpcClient.parseStrictHash32(entry.txId)
            ?: throw IllegalArgumentException("Invalid tx_id")
        require(entry.asset == AssetId.USDC_BASE || entry.asset == AssetId.ETH_BASE) {
            "Unsupported Base chat payment asset: ${entry.asset.wireId}"
        }
        require(entry.amountUnits > BigInteger.ZERO && entry.amountUnits <= BaseConstants.MAX_UINT256) {
            "Invalid amount_units"
        }
        val cleanSender = entry.senderPubkey.trim().lowercase(Locale.ROOT)
        require(HEX64_LOWER.matches(cleanSender)) { "Invalid sender_pubkey" }
        val cleanMessageId = entry.messageId.trim()
        require(cleanMessageId.isNotEmpty()) { "Invalid message_id" }
        val cleanOwner = Eip55.normalize(entry.ownerAddress)
            ?: throw IllegalArgumentException("Invalid owner_address")

        return synchronized(lock) {
            if (closedForWipe) {
                throw BaseDatabaseClosedException()
            }
            if (wipeGeneration.get() != expectedWipeGeneration || !isCurrent()) {
                return@synchronized TipClaimIfCurrentResult.WIPED
            }
            val db = writableDatabase
            db.beginTransaction()
            try {
                val existing = db.rawQuery(
                    "SELECT * FROM $TABLE_VERIFIED_CHAT_PAYMENTS WHERE tx_id = ? LIMIT 1",
                    arrayOf(cleanTxId)
                ).use { c -> if (c.moveToFirst()) readVerifiedChatPaymentClaim(c) else null }

                if (existing != null) {
                    val sameClaim = existing.messageId == cleanMessageId &&
                        existing.senderPubkey == cleanSender &&
                        existing.asset == entry.asset &&
                        existing.amountUnits == entry.amountUnits &&
                        existing.ownerAddress.equals(cleanOwner, ignoreCase = true)
                    if (sameClaim) {
                        db.setTransactionSuccessful()
                    }
                    return@synchronized if (sameClaim) {
                        TipClaimIfCurrentResult.CLAIMED
                    } else {
                        TipClaimIfCurrentResult.ALREADY_CLAIMED
                    }
                }

                val rowId = db.insertWithOnConflict(
                    TABLE_VERIFIED_CHAT_PAYMENTS,
                    null,
                    verifiedChatPaymentContentValues(
                        cleanTxId = cleanTxId,
                        asset = entry.asset,
                        amountUnits = entry.amountUnits,
                        cleanSender = cleanSender,
                        cleanMessageId = cleanMessageId,
                        checkedAtMs = entry.checkedAtMs,
                        cleanOwner = cleanOwner
                    ),
                    SQLiteDatabase.CONFLICT_IGNORE
                )
                if (rowId == -1L) {
                    return@synchronized TipClaimIfCurrentResult.ALREADY_CLAIMED
                }
                db.setTransactionSuccessful()
                TipClaimIfCurrentResult.CLAIMED
            } finally {
                db.endTransaction()
            }
        }
    }

    fun getVerifiedChatPaymentByTxId(txId: String): VerifiedBaseChatPaymentClaim? = synchronized(lock) {
        val cleanTx = BaseRpcClient.parseStrictHash32(txId) ?: return@synchronized null
        readableDatabase.rawQuery(
            "SELECT * FROM $TABLE_VERIFIED_CHAT_PAYMENTS WHERE tx_id = ? LIMIT 1",
            arrayOf(cleanTx)
        ).use { c -> if (c.moveToFirst()) readVerifiedChatPaymentClaim(c) else null }
    }

    private fun verifiedChatPaymentContentValues(
        cleanTxId: String,
        asset: AssetId,
        amountUnits: BigInteger,
        cleanSender: String,
        cleanMessageId: String,
        checkedAtMs: Long,
        cleanOwner: String
    ): ContentValues = ContentValues().apply {
        put("tx_id", cleanTxId)
        put("asset", asset.wireId)
        put("amount_units", amountUnits.toString())
        put("sender_pubkey", cleanSender)
        put("message_id", cleanMessageId)
        put("checked_at_ms", checkedAtMs)
        put("owner_address", cleanOwner)
    }

    private fun readVerifiedChatPaymentClaim(c: Cursor): VerifiedBaseChatPaymentClaim {
        val assetWire = c.getString(c.getColumnIndexOrThrow("asset"))
        val asset = AssetId.fromWireId(assetWire)
            ?.takeIf { it == AssetId.USDC_BASE || it == AssetId.ETH_BASE }
            ?: throw IllegalStateException("Corrupt Base chat payment asset: $assetWire")
        return VerifiedBaseChatPaymentClaim(
            txId = c.getString(c.getColumnIndexOrThrow("tx_id")),
            asset = asset,
            amountUnits = parseStrictDecimalBigInteger(
                c.getString(c.getColumnIndexOrThrow("amount_units")),
                "amount_units"
            ),
            senderPubkey = c.getString(c.getColumnIndexOrThrow("sender_pubkey")),
            messageId = c.getString(c.getColumnIndexOrThrow("message_id")),
            checkedAtMs = c.getLong(c.getColumnIndexOrThrow("checked_at_ms")),
            ownerAddress = c.getString(c.getColumnIndexOrThrow("owner_address"))
        )
    }

    private fun verifiedTipContentValues(
        entry: VerifiedBaseTipReceiptCache,
        cleanEventId: String,
        cleanTxId: String
    ): ContentValues = ContentValues().apply {
        put("event_id", cleanEventId)
        put("tx_id", cleanTxId)
        put("asset", entry.asset.wireId)
        put("chain_id", entry.chainId)
        put("post_id", entry.postId.trim().lowercase(Locale.ROOT))
        put("recipient_pubkey", entry.recipientPubkey.trim().lowercase(Locale.ROOT))
        put("recipient_address", entry.recipientAddress)
        put("amount_units", entry.amountUnits.toString())
        put("verified", if (entry.verified) 1 else 0)
        put("checked_at_ms", entry.checkedAtMs)
        if (entry.evmFrom != null) put("evm_from", entry.evmFrom) else putNull("evm_from")
        put("sender_verified", if (entry.senderVerified) 1 else 0)
    }

    private fun readVerifiedTipReceipt(c: Cursor): VerifiedBaseTipReceiptCache {
        val assetWire = c.getString(c.getColumnIndexOrThrow("asset"))
        val asset = AssetId.fromWireId(assetWire)
            ?.takeIf { it == AssetId.USDC_BASE || it == AssetId.ETH_BASE }
            ?: throw IllegalStateException("Corrupt Base tip receipt asset: $assetWire")
        val evmFromCol = c.getColumnIndexOrThrow("evm_from")
        return VerifiedBaseTipReceiptCache(
            eventId = c.getString(c.getColumnIndexOrThrow("event_id")),
            txId = c.getString(c.getColumnIndexOrThrow("tx_id")),
            asset = asset,
            chainId = c.getLong(c.getColumnIndexOrThrow("chain_id")),
            postId = c.getString(c.getColumnIndexOrThrow("post_id")),
            recipientPubkey = c.getString(c.getColumnIndexOrThrow("recipient_pubkey")),
            recipientAddress = c.getString(c.getColumnIndexOrThrow("recipient_address")),
            amountUnits = parseStrictDecimalBigInteger(
                c.getString(c.getColumnIndexOrThrow("amount_units")),
                "amount_units"
            ),
            verified = c.getInt(c.getColumnIndexOrThrow("verified")) == 1,
            checkedAtMs = c.getLong(c.getColumnIndexOrThrow("checked_at_ms")),
            evmFrom = if (!c.isNull(evmFromCol)) c.getString(evmFromCol) else null,
            senderVerified = c.getInt(c.getColumnIndexOrThrow("sender_verified")) == 1
        )
    }

    private fun paymentContentValues(record: BasePaymentRecord): ContentValues = ContentValues().apply {
        put("tx_hash", record.txHash)
        put("chain_id", record.chainId)
        put("asset", record.asset.name)
        put("kind", record.kind.name)
        put("nonce", record.nonce.toString())
        put("raw_tx", record.rawTxHex)
        put("from_addr", record.fromAddr)
        put("to_addr", record.toAddr)
        put("amount_units", record.amountUnits.toString())
        put("gas_limit", record.gasLimit.toString())
        put("max_fee_per_gas", record.maxFeePerGas.toString())
        put("max_priority_fee_per_gas", record.maxPriorityFeePerGas.toString())
        put("l1_fee_ceiling_wei", record.l1FeeCeilingWei.toString())
        put("max_fee_wei", record.maxFeeWei.toString())
        put("status", record.status.name)
        if (record.statusDetail != null) put("status_detail", record.statusDetail) else putNull("status_detail")
        if (record.replacedByTxHash != null) put("replaced_by_tx_hash", record.replacedByTxHash) else putNull("replaced_by_tx_hash")
        if (record.peerPubkey != null) put("peer_pubkey", record.peerPubkey) else putNull("peer_pubkey")
        if (record.postId != null) put("post_id", record.postId) else putNull("post_id")
        put("fee_spent", if (record.feeSpent) 1 else 0)
        if (record.unknownSinceMs != null) put("unknown_since_ms", record.unknownSinceMs) else putNull("unknown_since_ms")
        put("rebroadcast_count", record.rebroadcastCount)
        if (record.belowBaseFeeSinceMs != null) put("below_base_fee_since_ms", record.belowBaseFeeSinceMs) else putNull("below_base_fee_since_ms")
        put("created_at_ms", record.createdAtMs)
        put("updated_at_ms", record.updatedAtMs)
        put("ever_broadcast", if (record.everBroadcast) 1 else 0)
        if (record.noncePassedSinceMs != null) put("nonce_passed_since_ms", record.noncePassedSinceMs) else putNull("nonce_passed_since_ms")
        put("nonce_passed_checks", record.noncePassedChecks)
        if (record.underpricedMaxFeePerGas != null) put("underpriced_max_fee_per_gas", record.underpricedMaxFeePerGas.toString()) else putNull("underpriced_max_fee_per_gas")
        if (record.underpricedPriorityFeePerGas != null) put("underpriced_priority_fee_per_gas", record.underpricedPriorityFeePerGas.toString()) else putNull("underpriced_priority_fee_per_gas")
        if (record.cancelOfTxHash != null) put("cancel_of_tx_hash", record.cancelOfTxHash) else putNull("cancel_of_tx_hash")
    }

    private fun readPayment(c: Cursor): BasePaymentRecord {
        val assetName = c.getString(c.getColumnIndexOrThrow("asset"))
        val asset = when (assetName) {
            AssetId.USDC_BASE.name -> AssetId.USDC_BASE
            AssetId.ETH_BASE.name -> AssetId.ETH_BASE
            else -> throw IllegalStateException("Corrupt Base payment asset: $assetName")
        }
        val kindName = c.getString(c.getColumnIndexOrThrow("kind"))
        val kind = BaseSendKind.valueOf(kindName)
        val statusName = c.getString(c.getColumnIndexOrThrow("status"))
        val status = BasePaymentStatus.valueOf(statusName)

        val statusDetailCol = c.getColumnIndexOrThrow("status_detail")
        val replacedCol = c.getColumnIndexOrThrow("replaced_by_tx_hash")
        val peerCol = c.getColumnIndexOrThrow("peer_pubkey")
        val postCol = c.getColumnIndexOrThrow("post_id")
        val unknownCol = c.getColumnIndexOrThrow("unknown_since_ms")
        val belowCol = c.getColumnIndexOrThrow("below_base_fee_since_ms")
        val noncePassedSinceCol = c.getColumnIndexOrThrow("nonce_passed_since_ms")
        val underpricedMaxCol = c.getColumnIndexOrThrow("underpriced_max_fee_per_gas")
        val underpricedPrioCol = c.getColumnIndexOrThrow("underpriced_priority_fee_per_gas")
        val cancelOfCol = c.getColumnIndexOrThrow("cancel_of_tx_hash")

        return BasePaymentRecord(
            txHash = c.getString(c.getColumnIndexOrThrow("tx_hash")),
            chainId = c.getLong(c.getColumnIndexOrThrow("chain_id")),
            asset = asset,
            kind = kind,
            nonce = parseStrictDecimalBigInteger(c.getString(c.getColumnIndexOrThrow("nonce")), "nonce"),
            rawTxHex = c.getString(c.getColumnIndexOrThrow("raw_tx")),
            fromAddr = c.getString(c.getColumnIndexOrThrow("from_addr")),
            toAddr = c.getString(c.getColumnIndexOrThrow("to_addr")),
            amountUnits = parseStrictDecimalBigInteger(c.getString(c.getColumnIndexOrThrow("amount_units")), "amount_units"),
            gasLimit = parseStrictDecimalBigInteger(c.getString(c.getColumnIndexOrThrow("gas_limit")), "gas_limit"),
            maxFeePerGas = parseStrictDecimalBigInteger(c.getString(c.getColumnIndexOrThrow("max_fee_per_gas")), "max_fee_per_gas"),
            maxPriorityFeePerGas = parseStrictDecimalBigInteger(c.getString(c.getColumnIndexOrThrow("max_priority_fee_per_gas")), "max_priority_fee_per_gas"),
            l1FeeCeilingWei = parseStrictDecimalBigInteger(c.getString(c.getColumnIndexOrThrow("l1_fee_ceiling_wei")), "l1_fee_ceiling_wei"),
            maxFeeWei = parseStrictDecimalBigInteger(c.getString(c.getColumnIndexOrThrow("max_fee_wei")), "max_fee_wei"),
            status = status,
            statusDetail = if (!c.isNull(statusDetailCol)) c.getString(statusDetailCol) else null,
            replacedByTxHash = if (!c.isNull(replacedCol)) c.getString(replacedCol) else null,
            peerPubkey = if (!c.isNull(peerCol)) c.getString(peerCol) else null,
            postId = if (!c.isNull(postCol)) c.getString(postCol) else null,
            feeSpent = c.getInt(c.getColumnIndexOrThrow("fee_spent")) == 1,
            unknownSinceMs = if (!c.isNull(unknownCol)) c.getLong(unknownCol) else null,
            rebroadcastCount = c.getInt(c.getColumnIndexOrThrow("rebroadcast_count")),
            belowBaseFeeSinceMs = if (!c.isNull(belowCol)) c.getLong(belowCol) else null,
            createdAtMs = c.getLong(c.getColumnIndexOrThrow("created_at_ms")),
            updatedAtMs = c.getLong(c.getColumnIndexOrThrow("updated_at_ms")),
            everBroadcast = c.getInt(c.getColumnIndexOrThrow("ever_broadcast")) == 1,
            noncePassedSinceMs = if (!c.isNull(noncePassedSinceCol)) c.getLong(noncePassedSinceCol) else null,
            noncePassedChecks = c.getInt(c.getColumnIndexOrThrow("nonce_passed_checks")),
            underpricedMaxFeePerGas = if (!c.isNull(underpricedMaxCol)) {
                parseStrictDecimalBigInteger(c.getString(underpricedMaxCol), "underpriced_max_fee_per_gas")
            } else {
                null
            },
            underpricedPriorityFeePerGas = if (!c.isNull(underpricedPrioCol)) {
                parseStrictDecimalBigInteger(c.getString(underpricedPrioCol), "underpriced_priority_fee_per_gas")
            } else {
                null
            },
            cancelOfTxHash = if (!c.isNull(cancelOfCol)) c.getString(cancelOfCol) else null
        )
    }

    private fun parseStrictDecimalBigInteger(raw: String, column: String): BigInteger {
        if (raw.isEmpty() || !raw.all { it in '0'..'9' }) {
            throw IllegalStateException("Corrupt decimal integer in $column")
        }
        return BigInteger(raw)
    }

    companion object {
        const val DB_NAME: String = "base_wallet.db"
        private const val TABLE_PAYMENTS: String = "base_payments"
        private const val TABLE_VERIFIED_TIP_RECEIPTS: String = "verified_base_tip_receipts"
        private const val TABLE_VERIFIED_CHAT_PAYMENTS: String = "verified_base_chat_payments"
        private const val DB_VERSION: Int = 5
        private val HEX64_LOWER = Regex("^[0-9a-f]{64}$")

        private val wipeGeneration = AtomicLong(0L)

        fun currentWipeGeneration(): Long = wipeGeneration.get()

        @Volatile
        private var instance: BaseDatabase? = null

        fun getInstance(context: Context): BaseDatabase =
            instance ?: synchronized(this) {
                instance ?: BaseDatabase(context.applicationContext, inMemory = false).also { instance = it }
            }

        fun closeAndDeleteDatabase(context: Context): Boolean = synchronized(this) {
            wipeGeneration.incrementAndGet()
            val existing = instance
            instance = null
            if (existing != null) {
                runCatching {
                    existing.closeForWipe()
                }
            }
            val appCtx = context.applicationContext ?: context
            val dbFile = appCtx.getDatabasePath(DB_NAME)
            val sidecars = listOf(
                java.io.File("${dbFile.path}-wal"),
                java.io.File("${dbFile.path}-shm"),
                java.io.File("${dbFile.path}-journal")
            )
            if (dbFile.exists() || sidecars.any { it.exists() }) {
                runCatching { appCtx.deleteDatabase(DB_NAME) }
                if (dbFile.exists()) {
                    runCatching { dbFile.delete() }
                }
                for (sidecar in sidecars) {
                    if (sidecar.exists()) {
                        runCatching { sidecar.delete() }
                    }
                }
            }
            !dbFile.exists() && sidecars.none { it.exists() }
        }

        fun createInMemoryForTests(context: Context): BaseDatabase =
            BaseDatabase(context.applicationContext, inMemory = true)

        internal fun openAtPathForTests(context: Context, path: String): BaseDatabase =
            BaseDatabase(context.applicationContext, inMemory = false, dbName = path)
    }
}

open class BasePaymentLedger(
    internal val db: BaseDatabase,
    private val nowMs: () -> Long = System::currentTimeMillis
) {
    open fun createSubmitting(record: BasePaymentRecord): BasePaymentRecord {
        val clean = normalizeForInsert(record)
        require(clean.status == BasePaymentStatus.SUBMITTING) {
            "New ledger rows must start in SUBMITTING, got ${clean.status}"
        }
        require(clean.replacedByTxHash == null) {
            "New SUBMITTING row cannot already set replacedByTxHash"
        }
        require(clean.maxFeeWei <= BaseConstants.MAX_TOTAL_FEE_WEI) {
            "maxFeeWei (${clean.maxFeeWei}) exceeds MAX_TOTAL_FEE_WEI (${BaseConstants.MAX_TOTAL_FEE_WEI})"
        }
        verifyRawTxMatchesHash(clean)

        return db.runInTransaction {
            val dup = db.getPaymentByTxHashInTransaction(clean.txHash)
            if (dup != null) {
                if (!(dup.status == BasePaymentStatus.FAILED && !dup.feeSpent)) {
                    throw BaseLedgerDuplicateTxException(
                        existing = dup,
                        message = "Base payment ${clean.txHash} already exists in status ${dup.status}" +
                            if (dup.status == BasePaymentStatus.FAILED) " (feeSpent=${dup.feeSpent})" else ""
                    )
                }
            }
            val sameNonceMined = db.getMinedPaymentsForNonceInTransaction(clean.fromAddr, clean.nonce)
            if (sameNonceMined.isNotEmpty()) {
                throw BaseLedgerNonceConflictException(
                    nonce = clean.nonce,
                    message = "Nonce ${clean.nonce} was already mined by ${sameNonceMined.first().txHash}"
                )
            }
            val sameNonceOpen = db.getOpenPaymentsForNonceInTransaction(clean.fromAddr, clean.nonce)
            if (clean.kind == BaseSendKind.CANCEL) {
                val targetHash = requireNotNull(clean.cancelOfTxHash) {
                    "CANCEL row must specify cancelOfTxHash"
                }
                val target = db.getPaymentByTxHashInTransaction(targetHash)
                    ?: throw IllegalStateException("Cancel target payment $targetHash not found")
                require(target.fromAddr.equals(clean.fromAddr, ignoreCase = true)) {
                    "Cancel target fromAddr mismatch"
                }
                require(target.nonce == clean.nonce) {
                    "Cancel target nonce mismatch"
                }
                require(target.kind != BaseSendKind.CANCEL) {
                    "Cannot cancel a CANCEL payment"
                }
                check(target.status.isOpen || target.status == BasePaymentStatus.DROPPED) {
                    "Cannot cancel payment $targetHash in status ${target.status}"
                }
                check(!target.status.isOpen || target.everBroadcast) {
                    "Cannot cancel payment $targetHash that was never broadcast"
                }
                val sameNonceReplaced = db.getPaymentsForNonceInTransaction(clean.fromAddr, clean.nonce)
                    .filter { it.status == BasePaymentStatus.REPLACED }
                if (sameNonceReplaced.isNotEmpty()) {
                    throw BaseLedgerNonceConflictException(
                        nonce = clean.nonce,
                        message = "Nonce ${clean.nonce} is already used (${sameNonceReplaced.first().txHash} was replaced)"
                    )
                }
                val openCancels = sameNonceOpen.filter { it.kind == BaseSendKind.CANCEL }
                if (openCancels.isNotEmpty()) {
                    throw BaseLedgerNonceConflictException(
                        nonce = clean.nonce,
                        message = "Nonce ${clean.nonce} already has an open cancel ${openCancels.first().txHash}"
                    )
                }
            } else if (sameNonceOpen.isNotEmpty()) {
                throw BaseLedgerNonceConflictException(
                    nonce = clean.nonce,
                    message = "Nonce ${clean.nonce} is already held open by ${sameNonceOpen.first().txHash}"
                )
            }
            if (dup == null) {
                db.insertPaymentInTransaction(clean)
                clean
            } else {
                verifySameSignedTransaction(dup, clean)
                applyTransitionInTransaction(
                    existing = dup,
                    to = BasePaymentStatus.SUBMITTING,
                    allowSameNonceOpenOnRetry = clean.kind == BaseSendKind.CANCEL,
                    edit = {
                        it.copy(
                            kind = clean.kind,
                            l1FeeCeilingWei = clean.l1FeeCeilingWei,
                            maxFeeWei = clean.maxFeeWei,
                            statusDetail = clean.statusDetail,
                            replacedByTxHash = null,
                            peerPubkey = clean.peerPubkey,
                            postId = clean.postId,
                            feeSpent = false,
                            unknownSinceMs = null,
                            rebroadcastCount = 0,
                            belowBaseFeeSinceMs = null,
                            createdAtMs = clean.createdAtMs,
                            updatedAtMs = clean.updatedAtMs,
                            everBroadcast = false,
                            noncePassedSinceMs = null,
                            noncePassedChecks = 0,
                            underpricedMaxFeePerGas = null,
                            underpricedPriorityFeePerGas = null,
                            cancelOfTxHash = clean.cancelOfTxHash
                        )
                    }
                )
            }
        }
    }

    open fun createReplacement(
        oldTxHash: String,
        replacement: BasePaymentRecord
    ): BasePaymentRecord {
        val cleanOldHash = requireValidTxHash(oldTxHash)
        val cleanNew = normalizeForInsert(replacement)
        require(cleanNew.status == BasePaymentStatus.SUBMITTING) {
            "Replacement ledger row must start in SUBMITTING, got ${cleanNew.status}"
        }
        require(cleanNew.txHash != cleanOldHash) {
            "Replacement txHash must differ from replaced txHash"
        }
        require(cleanNew.replacedByTxHash == null) {
            "New replacement row cannot already set replacedByTxHash"
        }
        require(cleanNew.maxFeeWei <= BaseConstants.MAX_TOTAL_FEE_WEI) {
            "Replacement maxFeeWei (${cleanNew.maxFeeWei}) exceeds MAX_TOTAL_FEE_WEI (${BaseConstants.MAX_TOTAL_FEE_WEI})"
        }
        verifyRawTxMatchesHash(cleanNew)

        return db.runInTransaction {
            val old = db.getPaymentByTxHashInTransaction(cleanOldHash)
                ?: throw IllegalStateException("Original payment $cleanOldHash not found")
            check(old.status.isOpen) {
                "Cannot fee-bump terminal payment $cleanOldHash in status ${old.status}"
            }
            if (old.replacedByTxHash != null) {
                val existingNext = db.getPaymentByTxHashInTransaction(old.replacedByTxHash)
                check(existingNext == null || !existingNext.status.isOpen) {
                    "Payment $cleanOldHash already linked to open replacement ${old.replacedByTxHash}"
                }
            }
            val sameNonceMined = db.getMinedPaymentsForNonceInTransaction(old.fromAddr, old.nonce)
            if (sameNonceMined.isNotEmpty()) {
                throw BaseLedgerNonceConflictException(
                    nonce = old.nonce,
                    message = "Nonce ${old.nonce} was already mined by ${sameNonceMined.first().txHash}"
                )
            }
            val dup = db.getPaymentByTxHashInTransaction(cleanNew.txHash)
            if (dup != null) {
                if (!(dup.status == BasePaymentStatus.FAILED && !dup.feeSpent)) {
                    throw BaseLedgerDuplicateTxException(
                        existing = dup,
                        message = "Replacement payment ${cleanNew.txHash} already exists in status ${dup.status}" +
                            if (dup.status == BasePaymentStatus.FAILED) " (feeSpent=${dup.feeSpent})" else ""
                    )
                }
                verifySameSignedTransaction(dup, cleanNew)
            }

            require(cleanNew.chainId == old.chainId) { "Replacement chainId mismatch" }
            require(cleanNew.fromAddr == old.fromAddr) { "Replacement fromAddr mismatch" }
            require(cleanNew.toAddr == old.toAddr) { "Replacement toAddr mismatch" }
            require(cleanNew.asset == old.asset) { "Replacement asset mismatch" }
            require(cleanNew.amountUnits == old.amountUnits) { "Replacement amount mismatch" }
            require(cleanNew.nonce == old.nonce) { "Replacement nonce mismatch" }
            require(cleanNew.kind == old.kind) { "Replacement kind mismatch" }
            require(cleanNew.peerPubkey == old.peerPubkey) { "Replacement peerPubkey mismatch" }
            require(cleanNew.postId == old.postId) { "Replacement postId mismatch" }
            require(cleanNew.cancelOfTxHash == old.cancelOfTxHash) { "Replacement cancelOfTxHash mismatch" }

            val minMaxFee = bumpFeeAtLeast10Percent(old.maxFeePerGas)
            val minPriority = bumpFeeAtLeast10Percent(old.maxPriorityFeePerGas)
            require(cleanNew.maxFeePerGas >= minMaxFee) {
                "Replacement maxFeePerGas (${cleanNew.maxFeePerGas}) must be >= $minMaxFee (+10%)"
            }
            require(cleanNew.maxPriorityFeePerGas >= minPriority) {
                "Replacement maxPriorityFeePerGas (${cleanNew.maxPriorityFeePerGas}) must be >= $minPriority (+10%)"
            }

            val persistedNew = if (dup == null) {
                db.insertPaymentInTransaction(cleanNew)
                cleanNew
            } else {
                applyTransitionInTransaction(
                    existing = dup,
                    to = BasePaymentStatus.SUBMITTING,
                    allowSameNonceOpenOnRetry = true,
                    edit = {
                        it.copy(
                            kind = cleanNew.kind,
                            l1FeeCeilingWei = cleanNew.l1FeeCeilingWei,
                            maxFeeWei = cleanNew.maxFeeWei,
                            statusDetail = cleanNew.statusDetail,
                            replacedByTxHash = null,
                            peerPubkey = cleanNew.peerPubkey,
                            postId = cleanNew.postId,
                            feeSpent = false,
                            unknownSinceMs = null,
                            rebroadcastCount = 0,
                            belowBaseFeeSinceMs = null,
                            createdAtMs = cleanNew.createdAtMs,
                            updatedAtMs = cleanNew.updatedAtMs,
                            everBroadcast = false,
                            noncePassedSinceMs = null,
                            noncePassedChecks = 0,
                            underpricedMaxFeePerGas = null,
                            underpricedPriorityFeePerGas = null,
                            cancelOfTxHash = cleanNew.cancelOfTxHash
                        )
                    }
                )
            }
            applyTransitionInTransaction(
                existing = old,
                to = old.status,
                edit = {
                    it.copy(
                        replacedByTxHash = persistedNew.txHash,
                        updatedAtMs = maxOf(it.updatedAtMs, persistedNew.createdAtMs)
                    )
                }
            )
            persistedNew
        }
    }

    open fun transition(
        txHash: String,
        to: BasePaymentStatus,
        edit: (BasePaymentRecord) -> BasePaymentRecord = { it }
    ): BasePaymentRecord {
        val cleanHash = requireValidTxHash(txHash)
        return db.runInTransaction {
            val existing = db.getPaymentByTxHashInTransaction(cleanHash)
                ?: throw IllegalStateException("Base payment $cleanHash not found")
            applyTransitionInTransaction(existing = existing, to = to, edit = edit)
        }
    }

    open fun resolveNonceWinner(
        winningTxHash: String,
        winningStatus: BasePaymentStatus,
        feeSpent: Boolean,
        statusDetail: String? = null,
        updatedAtMs: Long = nowMs()
    ): BasePaymentRecord {
        require(winningStatus == BasePaymentStatus.CONFIRMED || winningStatus == BasePaymentStatus.FAILED) {
            "winningStatus must be CONFIRMED or FAILED, got $winningStatus"
        }
        require(feeSpent) {
            "Mined winning transaction ($winningStatus) must mark feeSpent=true"
        }
        val cleanWinner = requireValidTxHash(winningTxHash)
        return db.runInTransaction {
            val winner = db.getPaymentByTxHashInTransaction(cleanWinner)
                ?: throw IllegalStateException("Base payment $cleanWinner not found")
            val updatedWinner = applyTransitionInTransaction(
                existing = winner,
                to = winningStatus,
                edit = {
                    it.copy(
                        status = winningStatus,
                        statusDetail = statusDetail,
                        replacedByTxHash = null,
                        feeSpent = feeSpent,
                        updatedAtMs = maxOf(it.updatedAtMs, updatedAtMs)
                    )
                }
            )
            val siblings = db.getReplaceableSiblingsForNonceInTransaction(winner.fromAddr, winner.nonce)
            for (sibling in siblings) {
                if (sibling.txHash == updatedWinner.txHash) continue
                applyTransitionInTransaction(
                    existing = sibling,
                    to = BasePaymentStatus.REPLACED,
                    edit = {
                        it.copy(
                            status = BasePaymentStatus.REPLACED,
                            statusDetail = "Replaced by ${updatedWinner.txHash}",
                            replacedByTxHash = updatedWinner.txHash,
                            feeSpent = false,
                            updatedAtMs = maxOf(it.updatedAtMs, updatedAtMs)
                        )
                    }
                )
            }
            updatedWinner
        }
    }

    open fun markNonceReplacedExternally(
        fromAddress: String,
        nonce: BigInteger,
        statusDetail: String,
        updatedAtMs: Long = nowMs()
    ): List<BasePaymentRecord> {
        val normFrom = Eip55.normalize(fromAddress)
            ?: throw IllegalArgumentException("Invalid Base address")
        return db.runInTransaction {
            val openAtNonce = db.getOpenPaymentsForNonceInTransaction(normFrom, nonce)
            openAtNonce.map { row ->
                applyTransitionInTransaction(
                    existing = row,
                    to = BasePaymentStatus.REPLACED,
                    edit = {
                        it.copy(
                            status = BasePaymentStatus.REPLACED,
                            statusDetail = statusDetail,
                            feeSpent = false,
                            updatedAtMs = maxOf(it.updatedAtMs, updatedAtMs)
                        )
                    }
                )
            }
        }
    }

    open fun recordNoncePassedOrReplaceExternally(
        fromAddress: String,
        nonce: BigInteger,
        observedAtMs: Long = nowMs(),
        minChecks: Int = BaseWalletEngine.MIN_NONCE_PASSED_CHECKS_BEFORE_REPLACED,
        minGraceMs: Long = BaseWalletEngine.NONCE_PASSED_GRACE_MS,
        waitingStatusDetail: String = BaseWalletEngine.CHECKING_NONCE_STATUS_DETAIL,
        replacedStatusDetail: String = BaseWalletEngine.EXTERNAL_REPLACEMENT_DETAIL
    ): BaseNoncePassedResult {
        val normFrom = Eip55.normalize(fromAddress)
            ?: throw IllegalArgumentException("Invalid Base address")
        require(minChecks >= 1) { "minChecks must be at least 1" }
        require(minGraceMs >= 0L) { "minGraceMs must be non-negative" }
        return db.runInTransaction {
            val openAtNonce = db.getOpenPaymentsForNonceInTransaction(normFrom, nonce)
            if (openAtNonce.isEmpty()) {
                return@runInTransaction BaseNoncePassedResult(replaced = false, rows = emptyList())
            }
            val firstSeenMs = openAtNonce.mapNotNull { it.noncePassedSinceMs }.minOrNull() ?: observedAtMs
            val nextChecks = (openAtNonce.maxOfOrNull { it.noncePassedChecks } ?: 0) + 1
            val elapsedMs = (observedAtMs - firstSeenMs).coerceAtLeast(0L)
            if (nextChecks >= minChecks && elapsedMs >= minGraceMs) {
                val replacedRows = openAtNonce.map { row ->
                    applyTransitionInTransaction(
                        existing = row,
                        to = BasePaymentStatus.REPLACED,
                        edit = {
                            it.copy(
                                status = BasePaymentStatus.REPLACED,
                                statusDetail = replacedStatusDetail,
                                feeSpent = false,
                                updatedAtMs = maxOf(it.updatedAtMs, observedAtMs)
                            )
                        }
                    )
                }
                BaseNoncePassedResult(replaced = true, rows = replacedRows)
            } else {
                val waitingRows = openAtNonce.map { row ->
                    applyTransitionInTransaction(
                        existing = row,
                        to = row.status,
                        edit = {
                            it.copy(
                                statusDetail = waitingStatusDetail,
                                noncePassedSinceMs = firstSeenMs,
                                noncePassedChecks = nextChecks,
                                updatedAtMs = maxOf(it.updatedAtMs, observedAtMs)
                            )
                        }
                    )
                }
                BaseNoncePassedResult(replaced = false, rows = waitingRows)
            }
        }
    }

    open fun clearNoncePassedObservation(
        fromAddress: String,
        nonce: BigInteger,
        updatedAtMs: Long = nowMs()
    ): List<BasePaymentRecord> {
        val normFrom = Eip55.normalize(fromAddress)
            ?: throw IllegalArgumentException("Invalid Base address")
        return db.runInTransaction {
            val openAtNonce = db.getOpenPaymentsForNonceInTransaction(normFrom, nonce)
            openAtNonce.map { row ->
                if (row.noncePassedSinceMs == null && row.noncePassedChecks == 0) {
                    row
                } else {
                    applyTransitionInTransaction(
                        existing = row,
                        to = row.status,
                        edit = {
                            it.copy(
                                noncePassedSinceMs = null,
                                noncePassedChecks = 0,
                                updatedAtMs = maxOf(it.updatedAtMs, updatedAtMs)
                            )
                        }
                    )
                }
            }
        }
    }

    open fun unlinkFailedReplacement(
        oldTxHash: String,
        failedReplacementTxHash: String,
        statusDetail: String?,
        updatedAtMs: Long = nowMs(),
        recordUnderpricedFloor: Boolean = false
    ): BasePaymentRecord {
        val cleanOld = requireValidTxHash(oldTxHash)
        val cleanFailed = requireValidTxHash(failedReplacementTxHash)
        return db.runInTransaction {
            val failedRow = db.getPaymentByTxHashInTransaction(cleanFailed)
                ?: throw IllegalStateException("Replacement payment $cleanFailed not found")
            val updatedFailed = applyTransitionInTransaction(
                existing = failedRow,
                to = BasePaymentStatus.FAILED,
                edit = {
                    it.copy(
                        status = BasePaymentStatus.FAILED,
                        statusDetail = statusDetail,
                        feeSpent = false,
                        updatedAtMs = maxOf(it.updatedAtMs, updatedAtMs)
                    )
                }
            )
            val oldRow = db.getPaymentByTxHashInTransaction(cleanOld)
            if (oldRow != null && oldRow.status.isOpen && oldRow.replacedByTxHash == cleanFailed) {
                val nextUnderpricedMax = if (recordUnderpricedFloor) {
                    (oldRow.underpricedMaxFeePerGas ?: BigInteger.ZERO).max(failedRow.maxFeePerGas)
                } else {
                    oldRow.underpricedMaxFeePerGas
                }
                val nextUnderpricedPriority = if (recordUnderpricedFloor) {
                    (oldRow.underpricedPriorityFeePerGas ?: BigInteger.ZERO).max(failedRow.maxPriorityFeePerGas)
                } else {
                    oldRow.underpricedPriorityFeePerGas
                }
                applyTransitionInTransaction(
                    existing = oldRow,
                    to = oldRow.status,
                    edit = {
                        it.copy(
                            replacedByTxHash = null,
                            underpricedMaxFeePerGas = nextUnderpricedMax,
                            underpricedPriorityFeePerGas = nextUnderpricedPriority,
                            updatedAtMs = maxOf(it.updatedAtMs, updatedAtMs)
                        )
                    }
                )
            }
            updatedFailed
        }
    }

    open fun markDropped(
        droppedTxHash: String,
        statusDetail: String,
        rebroadcastCount: Int,
        updatedAtMs: Long = nowMs()
    ): BasePaymentRecord {
        val cleanDropped = requireValidTxHash(droppedTxHash)
        return db.runInTransaction {
            val target = db.getPaymentByTxHashInTransaction(cleanDropped)
                ?: throw IllegalStateException("Base payment $cleanDropped not found")
            val updated = applyTransitionInTransaction(
                existing = target,
                to = BasePaymentStatus.DROPPED,
                edit = {
                    it.copy(
                        status = BasePaymentStatus.DROPPED,
                        statusDetail = statusDetail,
                        feeSpent = false,
                        rebroadcastCount = maxOf(it.rebroadcastCount, rebroadcastCount),
                        updatedAtMs = maxOf(it.updatedAtMs, updatedAtMs)
                    )
                }
            )
            val openSiblings = db.getOpenPaymentsForNonceInTransaction(target.fromAddr, target.nonce)
            for (sibling in openSiblings) {
                if (sibling.replacedByTxHash == cleanDropped) {
                    applyTransitionInTransaction(
                        existing = sibling,
                        to = sibling.status,
                        edit = {
                            it.copy(
                                replacedByTxHash = null,
                                updatedAtMs = maxOf(it.updatedAtMs, updatedAtMs)
                            )
                        }
                    )
                }
            }
            updated
        }
    }

    fun getByTxHash(txHash: String): BasePaymentRecord? = db.getPaymentByTxHash(txHash)

    fun getPaymentsForAddress(address: String, limit: Int = 200): List<BasePaymentRecord> =
        db.getPaymentsForAddress(address, limit)

    fun getOpenPaymentsForAddress(address: String): List<BasePaymentRecord> =
        db.getOpenPaymentsForAddress(address)

    open fun getHighestOpenOrMinedNonce(address: String): BigInteger? =
        db.getHighestOpenOrMinedNonce(address)

    open fun getHighestOpenOrMinedNonceExcluding(address: String, excludeTxHash: String): BigInteger? =
        db.getHighestOpenOrMinedNonceExcluding(address, excludeTxHash)

    open fun getPaymentsForNonce(address: String, nonce: BigInteger): List<BasePaymentRecord> =
        db.getPaymentsForNonce(address, nonce)

    open fun getUnresolvedDroppedPaymentsForAddress(address: String): List<BasePaymentRecord> =
        db.getUnresolvedDroppedPaymentsForAddress(address, nowMs() - LATE_RECEIPT_WATCH_MS)

    fun getAllPayments(limit: Int = 200): List<BasePaymentRecord> = db.getAllPayments(limit)

    fun purgeOtherAddresses(keepAddress: String) = db.purgeOtherAddresses(keepAddress)

    fun wipeAll() = db.wipeAll()

    private fun applyTransitionInTransaction(
        existing: BasePaymentRecord,
        to: BasePaymentStatus,
        allowSameNonceOpenOnRetry: Boolean = false,
        edit: (BasePaymentRecord) -> BasePaymentRecord
    ): BasePaymentRecord {
        if (!canTransition(existing.status, to, feeSpent = existing.feeSpent)) {
            throw IllegalStateException(
                "Invalid Base payment transition ${existing.status} -> $to (feeSpent=${existing.feeSpent}) for ${existing.txHash}"
            )
        }
        if (existing.status == BasePaymentStatus.REPLACED &&
            existing.statusDetail != BaseWalletEngine.EXTERNAL_REPLACEMENT_DETAIL
        ) {
            throw IllegalStateException(
                "Base payment ${existing.txHash} was replaced by our own transaction and stays REPLACED"
            )
        }
        if (to == BasePaymentStatus.DROPPED && existing.everBroadcast) {
            throw IllegalStateException(
                "Cannot mark already-broadcast Base payment ${existing.txHash} as DROPPED"
            )
        }
        val isCleanFailedRetry =
            existing.status == BasePaymentStatus.FAILED &&
                !existing.feeSpent &&
                to == BasePaymentStatus.SUBMITTING
        if (isCleanFailedRetry && !allowSameNonceOpenOnRetry) {
            val sameNonceOpen = db.getOpenPaymentsForNonceInTransaction(existing.fromAddr, existing.nonce)
            if (sameNonceOpen.isNotEmpty()) {
                throw BaseLedgerNonceConflictException(
                    nonce = existing.nonce,
                    message = "Nonce ${existing.nonce} is already held open by ${sameNonceOpen.first().txHash}"
                )
            }
        }
        if (isCleanFailedRetry) {
            val sameNonceMined = db.getMinedPaymentsForNonceInTransaction(existing.fromAddr, existing.nonce)
            if (sameNonceMined.isNotEmpty()) {
                throw BaseLedgerNonceConflictException(
                    nonce = existing.nonce,
                    message = "Nonce ${existing.nonce} was already mined by ${sameNonceMined.first().txHash}"
                )
            }
        }
        val baseForEdit = when {
            existing.status == to -> existing
            isCleanFailedRetry -> existing.copy(
                status = BasePaymentStatus.SUBMITTING,
                statusDetail = null,
                replacedByTxHash = null,
                feeSpent = false,
                unknownSinceMs = null,
                rebroadcastCount = 0,
                belowBaseFeeSinceMs = null,
                everBroadcast = false,
                noncePassedSinceMs = null,
                noncePassedChecks = 0,
                underpricedMaxFeePerGas = null,
                underpricedPriorityFeePerGas = null
            )
            else -> existing.copy(
                status = to,
                feeSpent = if (to == BasePaymentStatus.CONFIRMED) true else existing.feeSpent
            )
        }
        val edited = edit(baseForEdit)
        require(edited.status == to) {
            "Transition edit cannot change target status $to to ${edited.status}"
        }
        val now = nowMs()
        val normalizedReplacedBy = edited.replacedByTxHash?.let { raw ->
            requireValidTxHash(raw).also {
                require(it != existing.txHash) { "replacedByTxHash cannot equal txHash" }
            }
        }
        if (existing.status == BasePaymentStatus.DROPPED && to == BasePaymentStatus.REPLACED) {
            require(normalizedReplacedBy != null) {
                "DROPPED -> REPLACED requires replacedByTxHash"
            }
        }
        if (existing.status == BasePaymentStatus.REPLACED && to == BasePaymentStatus.REPLACED) {
            require(normalizedReplacedBy != null) {
                "REPLACED -> REPLACED requires replacedByTxHash"
            }
            require(edited.statusDetail != BaseWalletEngine.EXTERNAL_REPLACEMENT_DETAIL) {
                "REPLACED -> REPLACED must replace external replacement statusDetail"
            }
        }
        val resolvedFeeSpent = when (to) {
            BasePaymentStatus.CONFIRMED -> true
            BasePaymentStatus.FAILED -> edited.feeSpent
            BasePaymentStatus.SUBMITTING,
            BasePaymentStatus.PENDING,
            BasePaymentStatus.REPLACED,
            BasePaymentStatus.DROPPED -> false
        }
        if (!canTransition(existing.status, to, feeSpent = existing.feeSpent, targetFeeSpent = resolvedFeeSpent)) {
            throw IllegalStateException(
                "Invalid Base payment transition ${existing.status} -> $to " +
                    "(feeSpent=${existing.feeSpent}, targetFeeSpent=$resolvedFeeSpent) for ${existing.txHash}"
            )
        }
        if (to == BasePaymentStatus.CONFIRMED || (to == BasePaymentStatus.FAILED && resolvedFeeSpent)) {
            val otherMined = db.getMinedPaymentsForNonceInTransaction(existing.fromAddr, existing.nonce)
                .firstOrNull { !it.txHash.equals(existing.txHash, ignoreCase = true) }
            if (otherMined != null) {
                throw BaseLedgerNonceConflictException(
                    nonce = existing.nonce,
                    message = "Nonce ${existing.nonce} was already mined by ${otherMined.txHash}"
                )
            }
        }
        val resolvedUnknownSince = when (to) {
            BasePaymentStatus.SUBMITTING,
            BasePaymentStatus.PENDING -> edited.unknownSinceMs
            BasePaymentStatus.CONFIRMED,
            BasePaymentStatus.REPLACED,
            BasePaymentStatus.DROPPED,
            BasePaymentStatus.FAILED -> null
        }
        val resolvedBelowBaseFeeSince = when (to) {
            BasePaymentStatus.SUBMITTING,
            BasePaymentStatus.PENDING -> edited.belowBaseFeeSinceMs
            BasePaymentStatus.CONFIRMED,
            BasePaymentStatus.REPLACED,
            BasePaymentStatus.DROPPED,
            BasePaymentStatus.FAILED -> null
        }
        val resolvedEverBroadcast = when {
            isCleanFailedRetry -> false
            to == BasePaymentStatus.PENDING -> true
            else -> existing.everBroadcast || edited.everBroadcast
        }
        val resolvedNoncePassedSince = if (to.isOpen) edited.noncePassedSinceMs else null
        val resolvedNoncePassedChecks = if (to.isOpen) edited.noncePassedChecks else 0
        val resolvedUnderpricedMax = if (to.isOpen) edited.underpricedMaxFeePerGas else null
        val resolvedUnderpricedPriority = if (to.isOpen) edited.underpricedPriorityFeePerGas else null
        val nextUpdatedAt = if (edited.updatedAtMs != existing.updatedAtMs) {
            edited.updatedAtMs
        } else {
            maxOf(existing.updatedAtMs, now)
        }
        val next = if (isCleanFailedRetry) {
            verifySameSignedTransaction(existing, edited)
            require(normalizedReplacedBy == null) {
                "Retried SUBMITTING row cannot already set replacedByTxHash"
            }
            require(edited.maxFeeWei <= BaseConstants.MAX_TOTAL_FEE_WEI) {
                "maxFeeWei (${edited.maxFeeWei}) exceeds MAX_TOTAL_FEE_WEI (${BaseConstants.MAX_TOTAL_FEE_WEI})"
            }
            val retryUpdatedAt = if (edited.updatedAtMs != existing.updatedAtMs) {
                edited.updatedAtMs
            } else {
                maxOf(edited.createdAtMs, now)
            }
            existing.copy(
                kind = edited.kind,
                l1FeeCeilingWei = edited.l1FeeCeilingWei,
                maxFeeWei = edited.maxFeeWei,
                status = BasePaymentStatus.SUBMITTING,
                statusDetail = edited.statusDetail,
                replacedByTxHash = null,
                peerPubkey = edited.peerPubkey?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() },
                postId = edited.postId?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() },
                feeSpent = false,
                unknownSinceMs = resolvedUnknownSince,
                rebroadcastCount = edited.rebroadcastCount,
                belowBaseFeeSinceMs = resolvedBelowBaseFeeSince,
                createdAtMs = edited.createdAtMs,
                updatedAtMs = retryUpdatedAt,
                everBroadcast = resolvedEverBroadcast,
                noncePassedSinceMs = resolvedNoncePassedSince,
                noncePassedChecks = resolvedNoncePassedChecks,
                underpricedMaxFeePerGas = resolvedUnderpricedMax,
                underpricedPriorityFeePerGas = resolvedUnderpricedPriority,
                cancelOfTxHash = edited.cancelOfTxHash?.let(::requireValidTxHash)
            )
        } else {
            existing.copy(
                status = to,
                statusDetail = edited.statusDetail,
                replacedByTxHash = normalizedReplacedBy,
                feeSpent = resolvedFeeSpent,
                unknownSinceMs = resolvedUnknownSince,
                rebroadcastCount = maxOf(existing.rebroadcastCount, edited.rebroadcastCount),
                belowBaseFeeSinceMs = resolvedBelowBaseFeeSince,
                updatedAtMs = nextUpdatedAt,
                everBroadcast = resolvedEverBroadcast,
                noncePassedSinceMs = resolvedNoncePassedSince,
                noncePassedChecks = resolvedNoncePassedChecks,
                underpricedMaxFeePerGas = resolvedUnderpricedMax,
                underpricedPriorityFeePerGas = resolvedUnderpricedPriority
            )
        }
        val updatedRows = db.updatePaymentInTransaction(next)
        check(updatedRows == 1) { "Expected 1 updated row for ${existing.txHash}, got $updatedRows" }
        return next
    }

    private fun verifySameSignedTransaction(
        existing: BasePaymentRecord,
        incoming: BasePaymentRecord
    ) {
        require(existing.txHash == incoming.txHash) { "Retry txHash mismatch" }
        require(existing.chainId == incoming.chainId) { "Retry chainId mismatch" }
        require(existing.fromAddr == incoming.fromAddr) { "Retry fromAddr mismatch" }
        require(existing.toAddr == incoming.toAddr) { "Retry toAddr mismatch" }
        require(existing.asset == incoming.asset) { "Retry asset mismatch" }
        require(existing.nonce == incoming.nonce) { "Retry nonce mismatch" }
        require(existing.amountUnits == incoming.amountUnits) { "Retry amountUnits mismatch" }
        require(existing.gasLimit == incoming.gasLimit) { "Retry gasLimit mismatch" }
        require(existing.maxFeePerGas == incoming.maxFeePerGas) { "Retry maxFeePerGas mismatch" }
        require(existing.maxPriorityFeePerGas == incoming.maxPriorityFeePerGas) {
            "Retry maxPriorityFeePerGas mismatch"
        }
        require(existing.rawTxHex == incoming.rawTxHex) { "Retry rawTxHex mismatch" }
    }

    private fun normalizeForInsert(record: BasePaymentRecord): BasePaymentRecord = record.copy(
        txHash = requireValidTxHash(record.txHash),
        rawTxHex = BaseRpcClient.parseStrictHexData(record.rawTxHex)
            ?: throw IllegalArgumentException("Invalid rawTxHex"),
        fromAddr = Eip55.normalize(record.fromAddr)
            ?: throw IllegalArgumentException("Invalid fromAddr"),
        toAddr = Eip55.normalize(record.toAddr)
            ?: throw IllegalArgumentException("Invalid toAddr"),
        replacedByTxHash = record.replacedByTxHash?.let(::requireValidTxHash),
        peerPubkey = record.peerPubkey?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() },
        postId = record.postId?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() },
        cancelOfTxHash = record.cancelOfTxHash?.let(::requireValidTxHash)
    )

    private fun verifyRawTxMatchesHash(record: BasePaymentRecord) {
        val computedHash = "0x${toHexLower(Keccak.keccak256(record.rawTxBytes()))}"
        require(computedHash == record.txHash) {
            "Record txHash (${record.txHash}) does not match keccak256(rawTx) ($computedHash)"
        }
    }

    private fun requireValidTxHash(txHash: String): String =
        BaseRpcClient.parseStrictHash32(txHash)
            ?: throw IllegalArgumentException("Invalid transaction hash: ${txHash.take(80)}")

    companion object {
        private val HEX_LOWER = "0123456789abcdef".toCharArray()

        const val LATE_RECEIPT_WATCH_MS: Long = 24L * 60L * 60L * 1000L

        fun canTransition(
            from: BasePaymentStatus,
            to: BasePaymentStatus,
            feeSpent: Boolean = true,
            targetFeeSpent: Boolean = true
        ): Boolean = when (from) {
            BasePaymentStatus.SUBMITTING -> to == BasePaymentStatus.SUBMITTING ||
                to == BasePaymentStatus.PENDING ||
                to == BasePaymentStatus.CONFIRMED ||
                to == BasePaymentStatus.REPLACED ||
                to == BasePaymentStatus.DROPPED ||
                to == BasePaymentStatus.FAILED

            BasePaymentStatus.PENDING -> to == BasePaymentStatus.PENDING ||
                to == BasePaymentStatus.CONFIRMED ||
                to == BasePaymentStatus.REPLACED ||
                to == BasePaymentStatus.FAILED

            BasePaymentStatus.DROPPED -> to == BasePaymentStatus.CONFIRMED ||
                to == BasePaymentStatus.REPLACED ||
                (to == BasePaymentStatus.FAILED && targetFeeSpent)

            BasePaymentStatus.FAILED -> !feeSpent && to == BasePaymentStatus.SUBMITTING

            BasePaymentStatus.REPLACED -> to == BasePaymentStatus.CONFIRMED ||
                to == BasePaymentStatus.REPLACED ||
                (to == BasePaymentStatus.FAILED && targetFeeSpent)

            BasePaymentStatus.CONFIRMED -> false
        }

        fun nextNonce(
            rpcPendingNonce: BigInteger,
            highestOpenOrMinedNonce: BigInteger?
        ): BigInteger {
            require(rpcPendingNonce >= BigInteger.ZERO) { "rpcPendingNonce must be non-negative" }
            if (highestOpenOrMinedNonce != null) {
                require(highestOpenOrMinedNonce >= BigInteger.ZERO) {
                    "highestOpenOrMinedNonce must be non-negative"
                }
                return rpcPendingNonce.max(highestOpenOrMinedNonce.add(BigInteger.ONE))
            }
            return rpcPendingNonce
        }

        fun nextNonce(
            rpcPendingNonce: BigInteger,
            ledgerRows: Collection<BasePaymentRecord>
        ): BigInteger {
            val highestOpenOrMined = ledgerRows
                .asSequence()
                .filter { it.consumesOrReservesNonce }
                .map { it.nonce }
                .maxOrNull()
            return nextNonce(rpcPendingNonce, highestOpenOrMined)
        }

        fun bumpFeeAtLeast10Percent(value: BigInteger): BigInteger {
            require(value >= BigInteger.ZERO) { "Fee value must be non-negative" }
            if (value == BigInteger.ZERO) return BigInteger.ZERO
            return value.multiply(BigInteger.valueOf(110L))
                .add(BigInteger.valueOf(99L))
                .divide(BigInteger.valueOf(100L))
        }

        fun bumpCancelFee(value: BigInteger): BigInteger {
            require(value >= BigInteger.ZERO) { "Fee value must be non-negative" }
            if (value == BigInteger.ZERO) return BigInteger.ZERO
            return value.multiply(BigInteger.valueOf(9L))
                .add(BigInteger.valueOf(7L))
                .divide(BigInteger.valueOf(8L))
        }

        fun pendingCommitments(openRows: Collection<BasePaymentRecord>): BasePendingCommitments =
            computePendingCommitments(openRows.filter { it.status.isOpen })

        fun pendingCommitmentsExcludingNonce(
            openRows: Collection<BasePaymentRecord>,
            excludedNonce: BigInteger
        ): BasePendingCommitments = computePendingCommitments(
            openRows.filter { it.status.isOpen && it.nonce != excludedNonce }
        )

        private fun computePendingCommitments(rows: List<BasePaymentRecord>): BasePendingCommitments {
            if (rows.isEmpty()) return BasePendingCommitments()
            var usdcUnits = BigInteger.ZERO
            var ethPrincipalWei = BigInteger.ZERO
            var ethFeeWei = BigInteger.ZERO

            val byNonce = rows.groupBy { it.fromAddr.lowercase(Locale.ROOT) to it.nonce }
            for ((_, siblings) in byNonce) {
                val nonCancelSiblings = siblings.filter { it.kind != BaseSendKind.CANCEL }
                val cancelSiblings = siblings.filter { it.kind == BaseSendKind.CANCEL }

                val nonCancelFee = nonCancelSiblings.maxOfOrNull { it.maxFeeWei } ?: BigInteger.ZERO
                val cancelFee = cancelSiblings.maxOfOrNull { it.maxFeeWei } ?: BigInteger.ZERO
                ethFeeWei = ethFeeWei.add(nonCancelFee).add(cancelFee)

                val maxUsdcForNonce = nonCancelSiblings
                    .asSequence()
                    .filter { it.asset == AssetId.USDC_BASE }
                    .map { it.amountUnits }
                    .maxOrNull()
                if (maxUsdcForNonce != null) {
                    usdcUnits = usdcUnits.add(maxUsdcForNonce)
                }

                val maxEthForNonce = nonCancelSiblings
                    .asSequence()
                    .filter { it.asset == AssetId.ETH_BASE }
                    .map { it.amountUnits }
                    .maxOrNull()
                if (maxEthForNonce != null) {
                    ethPrincipalWei = ethPrincipalWei.add(maxEthForNonce)
                }
            }
            return BasePendingCommitments(
                pendingUsdcUnits = usdcUnits,
                pendingEthPrincipalWei = ethPrincipalWei,
                pendingEthFeeWei = ethFeeWei
            )
        }

        internal fun decodeHexBytes(hex0x: String): ByteArray {
            val clean = BaseRpcClient.parseStrictHexData(hex0x)
                ?: throw IllegalArgumentException("Malformed 0x hex data")
            val bodyLen = clean.length - 2
            val out = ByteArray(bodyLen / 2)
            for (i in out.indices) {
                val hi = hexNibble(clean[2 + i * 2])
                val lo = hexNibble(clean[2 + i * 2 + 1])
                out[i] = ((hi shl 4) or lo).toByte()
            }
            return out
        }

        private fun hexNibble(c: Char): Int = when (c) {
            in '0'..'9' -> c - '0'
            in 'a'..'f' -> c - 'a' + 10
            in 'A'..'F' -> c - 'A' + 10
            else -> throw IllegalArgumentException("Invalid hex char: $c")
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
}
