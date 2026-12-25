package app.kyrn.base

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import app.kyrn.wallet.AssetAmount
import app.kyrn.wallet.AssetId
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.math.BigInteger
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BasePaymentLedgerTest {
    private companion object {
        const val KEY_A_HEX = "0xd224f35c694af7f12be4ba18ac5a9e1ac774633200ab2302d23839cef0a12f03"
        const val ADDR_A = "0x1dD9058722aBEE7Eb7c24B7270c5F88D342E2e90"
        const val KEY_B_HEX = "0x1053fae1b3ac64f178bcc21026fd06a3f4544ec2f35338b001f02d1d8efa3d5f"
        const val ADDR_B = "0xF278cF59F82eDcf871d630F28EcC8056f25C1cdb"
        const val RECIPIENT_V = "0xd8dA6BF26964aF9D7eEd9e03E53415D37aA96045"
        const val RECIPIENT_DEAD = "0x000000000000000000000000000000000000dEaD"
    }

    private val openDbs = mutableListOf<BaseDatabase>()

    private fun context(): Context = ApplicationProvider.getApplicationContext()

    private fun openInMemoryDb(): BaseDatabase =
        BaseDatabase.createInMemoryForTests(context()).also { openDbs += it }

    @After
    fun tearDown() {
        openDbs.forEach { db -> runCatching { db.close() } }
        openDbs.clear()
        runCatching { BaseWalletRuntime.resetForTests() }
        runCatching { BaseDatabase.closeAndDeleteDatabase(context()) }
    }

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.removePrefix("0x")
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    private fun signedRecord(
        privateKeyHex: String = KEY_A_HEX,
        fromAddr: String = ADDR_A,
        toAddr: String = RECIPIENT_V,
        asset: AssetId = AssetId.USDC_BASE,
        kind: BaseSendKind = BaseSendKind.SEND,
        amountUnits: BigInteger = BigInteger.valueOf(1_000_000L),
        nonce: BigInteger = BigInteger.ZERO,
        gasLimit: BigInteger = if (asset == AssetId.USDC_BASE) BigInteger.valueOf(65_000L) else BigInteger.valueOf(21_000L),
        maxPriorityFeePerGas: BigInteger = BigInteger.valueOf(1_000_000L),
        maxFeePerGas: BigInteger = BigInteger.valueOf(12_000_000L),
        l1FeeCeilingWei: BigInteger = BigInteger.valueOf(1_000_000_000_000L),
        status: BasePaymentStatus = BasePaymentStatus.SUBMITTING,
        peerPubkey: String? = null,
        postId: String? = null,
        createdAtMs: Long = 1_000L,
        cancelOfTxHash: String? = null
    ): BasePaymentRecord {
        val priv = hexToBytes(privateKeyHex)
        val req = when (asset) {
            AssetId.USDC_BASE -> BaseSignRequest.UsdcTransfer(
                recipient = toAddr,
                amountUnits = amountUnits,
                expectedFrom = fromAddr,
                nonce = nonce,
                maxPriorityFeePerGas = maxPriorityFeePerGas,
                maxFeePerGas = maxFeePerGas,
                gasLimit = gasLimit,
                l1FeeCeilingWei = l1FeeCeilingWei
            )
            AssetId.ETH_BASE -> BaseSignRequest.EthSend(
                recipient = toAddr,
                valueWei = amountUnits,
                expectedFrom = fromAddr,
                nonce = nonce,
                maxPriorityFeePerGas = maxPriorityFeePerGas,
                maxFeePerGas = maxFeePerGas,
                gasLimit = gasLimit,
                l1FeeCeilingWei = l1FeeCeilingWei,
                isCancel = kind == BaseSendKind.CANCEL
            )
            AssetId.KAS -> error("Unsupported asset")
        }
        val signed = try {
            BaseSigner.sign(req, priv) as BaseSignResult.Signed
        } finally {
            priv.fill(0)
        }
        return BasePaymentRecord(
            txHash = signed.txHash,
            chainId = BaseConstants.CHAIN_ID,
            asset = asset,
            kind = kind,
            nonce = signed.nonce,
            rawTxHex = BaseRpcClient.encodeHexData(signed.rawTx),
            fromAddr = signed.from,
            toAddr = toAddr,
            amountUnits = amountUnits,
            gasLimit = gasLimit,
            maxFeePerGas = maxFeePerGas,
            maxPriorityFeePerGas = maxPriorityFeePerGas,
            l1FeeCeilingWei = l1FeeCeilingWei,
            maxFeeWei = signed.totalFeeCeilingWei,
            status = status,
            peerPubkey = peerPubkey,
            postId = postId,
            createdAtMs = createdAtMs,
            updatedAtMs = createdAtMs,
            cancelOfTxHash = cancelOfTxHash
        )
    }

    @Test
    fun canTransitionMatrixMatchesExactLegalAndIllegalMoves() {
        val expectedLegal = mapOf(
            BasePaymentStatus.SUBMITTING to setOf(
                BasePaymentStatus.SUBMITTING,
                BasePaymentStatus.PENDING,
                BasePaymentStatus.CONFIRMED,
                BasePaymentStatus.REPLACED,
                BasePaymentStatus.DROPPED,
                BasePaymentStatus.FAILED
            ),
            BasePaymentStatus.PENDING to setOf(
                BasePaymentStatus.PENDING,
                BasePaymentStatus.CONFIRMED,
                BasePaymentStatus.REPLACED,
                BasePaymentStatus.FAILED
            ),
            BasePaymentStatus.CONFIRMED to emptySet(),
            BasePaymentStatus.REPLACED to setOf(
                BasePaymentStatus.CONFIRMED,
                BasePaymentStatus.REPLACED,
                BasePaymentStatus.FAILED
            ),
            BasePaymentStatus.DROPPED to setOf(
                BasePaymentStatus.CONFIRMED,
                BasePaymentStatus.REPLACED,
                BasePaymentStatus.FAILED
            ),
            BasePaymentStatus.FAILED to emptySet()
        )

        for (from in BasePaymentStatus.values()) {
            for (to in BasePaymentStatus.values()) {
                val expected = to in expectedLegal.getValue(from)
                assertEquals(
                    "Unexpected transition allowance $from -> $to (default feeSpent=true)",
                    expected,
                    BasePaymentLedger.canTransition(from, to)
                )
                val expectedNoFeeSpent = if (from == BasePaymentStatus.FAILED) {
                    to == BasePaymentStatus.SUBMITTING
                } else {
                    expected
                }
                assertEquals(
                    "Unexpected transition allowance $from -> $to (feeSpent=false)",
                    expectedNoFeeSpent,
                    BasePaymentLedger.canTransition(from, to, feeSpent = false)
                )
            }
        }

        assertTrue(
            BasePaymentLedger.canTransition(
                BasePaymentStatus.DROPPED,
                BasePaymentStatus.FAILED,
                feeSpent = false,
                targetFeeSpent = true
            )
        )
        assertFalse(
            BasePaymentLedger.canTransition(
                BasePaymentStatus.DROPPED,
                BasePaymentStatus.FAILED,
                feeSpent = false,
                targetFeeSpent = false
            )
        )

        assertTrue(
            BasePaymentLedger.canTransition(
                BasePaymentStatus.REPLACED,
                BasePaymentStatus.FAILED,
                feeSpent = false,
                targetFeeSpent = true
            )
        )
        assertFalse(
            BasePaymentLedger.canTransition(
                BasePaymentStatus.REPLACED,
                BasePaymentStatus.FAILED,
                feeSpent = false,
                targetFeeSpent = false
            )
        )
        assertTrue(
            BasePaymentLedger.canTransition(
                BasePaymentStatus.REPLACED,
                BasePaymentStatus.REPLACED,
                feeSpent = false,
                targetFeeSpent = false
            )
        )
    }

    @Test
    fun illegalTransitionsThrowAndLeaveStoredRowUntouched() {
        val db = openInMemoryDb()
        var clock = 1_000L
        val ledger = BasePaymentLedger(db, nowMs = { clock })

        val row = ledger.createSubmitting(signedRecord(nonce = BigInteger.ZERO, createdAtMs = clock))
        clock = 2_000L
        val pending = ledger.transition(row.txHash, BasePaymentStatus.PENDING)
        assertEquals(BasePaymentStatus.PENDING, pending.status)

        try {
            ledger.transition(row.txHash, BasePaymentStatus.SUBMITTING) {
                it.copy(statusDetail = "should not stick")
            }
            fail("Expected PENDING -> SUBMITTING to fail")
        } catch (_: IllegalStateException) {
        }
        val afterIllegal = ledger.getByTxHash(row.txHash)!!
        assertEquals(BasePaymentStatus.PENDING, afterIllegal.status)
        assertNull(afterIllegal.statusDetail)

        clock = 3_000L
        val confirmed = ledger.transition(row.txHash, BasePaymentStatus.CONFIRMED)
        assertEquals(BasePaymentStatus.CONFIRMED, confirmed.status)
        assertTrue(confirmed.feeSpent)

        for (target in BasePaymentStatus.values()) {
            try {
                ledger.transition(row.txHash, target) { it.copy(statusDetail = "mutated") }
                fail("Expected CONFIRMED -> $target to fail")
            } catch (_: IllegalStateException) {
            }
        }
        val stillConfirmed = ledger.getByTxHash(row.txHash)!!
        assertEquals(BasePaymentStatus.CONFIRMED, stillConfirmed.status)
        assertNull(stillConfirmed.statusDetail)
        assertTrue(stillConfirmed.feeSpent)
        db.close()
    }

    @Test
    fun transitionIsAtomicAndRollsBackOnThrowingEdit() {
        val db = openInMemoryDb()
        val ledger = BasePaymentLedger(db, nowMs = { 5_000L })
        val first = ledger.createSubmitting(signedRecord(nonce = BigInteger.ZERO, createdAtMs = 1_000L))
        val bystander = signedRecord(nonce = BigInteger.ONE, createdAtMs = 2_000L)

        try {
            ledger.transition(first.txHash, BasePaymentStatus.PENDING) {
                db.insertPaymentInTransaction(bystander)
                throw RuntimeException("simulated crash mid-transaction")
            }
            fail("Expected simulated exception")
        } catch (_: RuntimeException) {
        }

        assertEquals(BasePaymentStatus.SUBMITTING, ledger.getByTxHash(first.txHash)?.status)
        assertNull(ledger.getByTxHash(bystander.txHash))
        db.close()
    }

    @Test
    fun nextNonceUsesMaxOfRpcPendingAndHighestOpenLedgerNoncePlusOne() {
        val openNonce3 = signedRecord(nonce = BigInteger.valueOf(3L))
        val openNonce7 = signedRecord(nonce = BigInteger.valueOf(7L))
        val confirmedNonce12 = signedRecord(nonce = BigInteger.valueOf(12L)).copy(
            status = BasePaymentStatus.CONFIRMED,
            feeSpent = true
        )
        val revertedNonce15 = signedRecord(nonce = BigInteger.valueOf(15L)).copy(
            status = BasePaymentStatus.FAILED,
            feeSpent = true
        )
        val cleanFailedNonce20 = signedRecord(nonce = BigInteger.valueOf(20L)).copy(
            status = BasePaymentStatus.FAILED,
            feeSpent = false
        )
        val droppedNonce25 = signedRecord(nonce = BigInteger.valueOf(25L)).copy(
            status = BasePaymentStatus.DROPPED
        )
        val replacedNonce30 = signedRecord(nonce = BigInteger.valueOf(30L)).copy(
            status = BasePaymentStatus.REPLACED
        )

        assertEquals(BigInteger.valueOf(5L), BasePaymentLedger.nextNonce(BigInteger.valueOf(5L), emptyList()))

        assertEquals(
            BigInteger.valueOf(5L),
            BasePaymentLedger.nextNonce(
                BigInteger.valueOf(5L),
                listOf(cleanFailedNonce20, droppedNonce25, replacedNonce30)
            )
        )

        assertEquals(
            BigInteger.valueOf(13L),
            BasePaymentLedger.nextNonce(BigInteger.valueOf(5L), listOf(confirmedNonce12, cleanFailedNonce20))
        )
        assertEquals(
            BigInteger.valueOf(16L),
            BasePaymentLedger.nextNonce(BigInteger.valueOf(5L), listOf(openNonce3, confirmedNonce12, revertedNonce15))
        )

        assertEquals(
            BigInteger.valueOf(8L),
            BasePaymentLedger.nextNonce(BigInteger.valueOf(4L), listOf(openNonce3, openNonce7, cleanFailedNonce20))
        )
        assertEquals(
            BigInteger.valueOf(8L),
            BasePaymentLedger.nextNonce(BigInteger.valueOf(7L), listOf(openNonce7))
        )

        assertEquals(
            BigInteger.valueOf(18L),
            BasePaymentLedger.nextNonce(BigInteger.valueOf(18L), listOf(openNonce3, openNonce7, revertedNonce15))
        )
    }

    @Test
    fun createSubmittingRejectsBadStatusHashMismatchCeilingOverflowDuplicateAndOpenNonceCollision() {
        val db = openInMemoryDb()
        val ledger = BasePaymentLedger(db, nowMs = { 10_000L })

        val base = signedRecord(nonce = BigInteger.ZERO)

        try {
            ledger.createSubmitting(base.copy(status = BasePaymentStatus.PENDING))
            fail("Expected PENDING createSubmitting to fail")
        } catch (_: IllegalArgumentException) {
        }

        try {
            ledger.createSubmitting(base.copy(txHash = "0x" + "ab".repeat(32)))
            fail("Expected hash mismatch to fail")
        } catch (_: IllegalArgumentException) {
        }

        val overCeilingFee = BaseConstants.MAX_TOTAL_FEE_WEI.add(BigInteger.ONE)
        val overCeilingL1 = overCeilingFee.subtract(base.gasLimit.multiply(base.maxFeePerGas))
        try {
            ledger.createSubmitting(base.copy(l1FeeCeilingWei = overCeilingL1, maxFeeWei = overCeilingFee))
            fail("Expected > MAX_TOTAL_FEE_WEI to fail")
        } catch (_: IllegalArgumentException) {
        }

        ledger.createSubmitting(base)

        try {
            ledger.createSubmitting(base)
            fail("Expected duplicate txHash to fail")
        } catch (_: IllegalStateException) {
        }

        val differentAtSameNonce = signedRecord(
            nonce = BigInteger.ZERO,
            toAddr = RECIPIENT_DEAD,
            amountUnits = BigInteger.valueOf(2_000_000L)
        )
        try {
            ledger.createSubmitting(differentAtSameNonce)
            fail("Expected same-nonce open collision to fail")
        } catch (_: IllegalStateException) {
        }

        ledger.transition(base.txHash, BasePaymentStatus.FAILED) { it.copy(feeSpent = false) }
        val reused = ledger.createSubmitting(differentAtSameNonce)
        assertEquals(differentAtSameNonce.txHash, reused.txHash)
        db.close()
    }

    @Test
    fun createReplacementValidatesSamePaymentAndTenPercentBumpAndLinksAtomically() {
        val db = openInMemoryDb()
        val ledger = BasePaymentLedger(db, nowMs = { 10_000L })

        val original = ledger.createSubmitting(
            signedRecord(
                nonce = BigInteger.valueOf(2L),
                amountUnits = BigInteger.valueOf(5_000_000L),
                maxPriorityFeePerGas = BigInteger.valueOf(1_000_000L),
                maxFeePerGas = BigInteger.valueOf(10_000_000L),
                createdAtMs = 10_000L
            )
        )
        ledger.transition(original.txHash, BasePaymentStatus.PENDING)

        val underpricedMaxFee = signedRecord(
            nonce = BigInteger.valueOf(2L),
            amountUnits = BigInteger.valueOf(5_000_000L),
            maxPriorityFeePerGas = BigInteger.valueOf(1_100_000L),
            maxFeePerGas = BigInteger.valueOf(10_999_999L),
            createdAtMs = 20_000L
        )
        try {
            ledger.createReplacement(original.txHash, underpricedMaxFee)
            fail("Expected <10% maxFeePerGas bump to fail")
        } catch (_: IllegalArgumentException) {
        }

        val underpricedPriority = signedRecord(
            nonce = BigInteger.valueOf(2L),
            amountUnits = BigInteger.valueOf(5_000_000L),
            maxPriorityFeePerGas = BigInteger.valueOf(1_099_999L),
            maxFeePerGas = BigInteger.valueOf(12_000_000L),
            createdAtMs = 20_000L
        )
        try {
            ledger.createReplacement(original.txHash, underpricedPriority)
            fail("Expected <10% maxPriorityFeePerGas bump to fail")
        } catch (_: IllegalArgumentException) {
        }

        val differentRecipient = signedRecord(
            nonce = BigInteger.valueOf(2L),
            toAddr = RECIPIENT_DEAD,
            amountUnits = BigInteger.valueOf(5_000_000L),
            maxPriorityFeePerGas = BigInteger.valueOf(1_100_000L),
            maxFeePerGas = BigInteger.valueOf(12_000_000L),
            createdAtMs = 20_000L
        )
        try {
            ledger.createReplacement(original.txHash, differentRecipient)
            fail("Expected recipient mismatch in replacement to fail")
        } catch (_: IllegalArgumentException) {
        }

        assertNull(ledger.getByTxHash(original.txHash)?.replacedByTxHash)

        val validReplacement = signedRecord(
            nonce = BigInteger.valueOf(2L),
            amountUnits = BigInteger.valueOf(5_000_000L),
            maxPriorityFeePerGas = BigInteger.valueOf(1_100_000L),
            maxFeePerGas = BigInteger.valueOf(11_000_000L),
            createdAtMs = 25_000L
        )
        val storedReplacement = ledger.createReplacement(original.txHash, validReplacement)
        assertEquals(BasePaymentStatus.SUBMITTING, storedReplacement.status)

        val reloadedOld = ledger.getByTxHash(original.txHash)!!
        assertEquals(BasePaymentStatus.PENDING, reloadedOld.status)
        assertEquals(storedReplacement.txHash, reloadedOld.replacedByTxHash)
        db.close()
    }

    @Test
    fun resolveNonceWinnerMarksSiblingReplacedInBothOrdersAndNeverDoubleCountsPending() {
        val db = openInMemoryDb()
        val ledger = BasePaymentLedger(db, nowMs = { 10_000L })

        val orig1 = ledger.createSubmitting(
            signedRecord(
                nonce = BigInteger.ZERO,
                amountUnits = BigInteger.valueOf(4_000_000L),
                maxPriorityFeePerGas = BigInteger.valueOf(1_000_000L),
                maxFeePerGas = BigInteger.valueOf(10_000_000L),
                createdAtMs = 1_000L
            )
        )
        ledger.transition(orig1.txHash, BasePaymentStatus.PENDING)
        val repl1 = ledger.createReplacement(
            orig1.txHash,
            signedRecord(
                nonce = BigInteger.ZERO,
                amountUnits = BigInteger.valueOf(4_000_000L),
                maxPriorityFeePerGas = BigInteger.valueOf(2_000_000L),
                maxFeePerGas = BigInteger.valueOf(20_000_000L),
                createdAtMs = 2_000L
            )
        )
        ledger.transition(repl1.txHash, BasePaymentStatus.PENDING)

        val commitments = BasePaymentLedger.pendingCommitments(ledger.getOpenPaymentsForAddress(ADDR_A))
        assertEquals(BigInteger.valueOf(4_000_000L), commitments.pendingUsdcUnits)
        assertEquals(BigInteger.ZERO, commitments.pendingEthPrincipalWei)
        assertEquals(repl1.maxFeeWei, commitments.pendingEthFeeWei)

        ledger.resolveNonceWinner(repl1.txHash, BasePaymentStatus.CONFIRMED, feeSpent = true, updatedAtMs = 3_000L)
        val finalOrig1 = ledger.getByTxHash(orig1.txHash)!!
        val finalRepl1 = ledger.getByTxHash(repl1.txHash)!!
        assertEquals(BasePaymentStatus.CONFIRMED, finalRepl1.status)
        assertTrue(finalRepl1.feeSpent)
        assertNull(finalRepl1.replacedByTxHash)
        assertEquals(BasePaymentStatus.REPLACED, finalOrig1.status)
        assertFalse(finalOrig1.feeSpent)
        assertEquals(repl1.txHash, finalOrig1.replacedByTxHash)
        assertEquals(BasePendingCommitments(), BasePaymentLedger.pendingCommitments(ledger.getOpenPaymentsForAddress(ADDR_A)))

        val orig2 = ledger.createSubmitting(
            signedRecord(
                nonce = BigInteger.ONE,
                asset = AssetId.ETH_BASE,
                amountUnits = BigInteger.valueOf(100_000_000_000_000L),
                maxPriorityFeePerGas = BigInteger.valueOf(1_000_000L),
                maxFeePerGas = BigInteger.valueOf(10_000_000L),
                createdAtMs = 4_000L
            )
        )
        ledger.transition(orig2.txHash, BasePaymentStatus.PENDING)
        val repl2 = ledger.createReplacement(
            orig2.txHash,
            signedRecord(
                nonce = BigInteger.ONE,
                asset = AssetId.ETH_BASE,
                amountUnits = BigInteger.valueOf(100_000_000_000_000L),
                maxPriorityFeePerGas = BigInteger.valueOf(2_000_000L),
                maxFeePerGas = BigInteger.valueOf(20_000_000L),
                createdAtMs = 5_000L
            )
        )

        val ethCommitments = BasePaymentLedger.pendingCommitments(ledger.getOpenPaymentsForAddress(ADDR_A))
        assertEquals(BigInteger.valueOf(100_000_000_000_000L), ethCommitments.pendingEthPrincipalWei)
        assertEquals(repl2.maxFeeWei, ethCommitments.pendingEthFeeWei)

        ledger.resolveNonceWinner(orig2.txHash, BasePaymentStatus.CONFIRMED, feeSpent = true, updatedAtMs = 6_000L)
        val finalOrig2 = ledger.getByTxHash(orig2.txHash)!!
        val finalRepl2 = ledger.getByTxHash(repl2.txHash)!!
        assertEquals(BasePaymentStatus.CONFIRMED, finalOrig2.status)
        assertTrue(finalOrig2.feeSpent)
        assertNull(finalOrig2.replacedByTxHash)
        assertEquals(BasePaymentStatus.REPLACED, finalRepl2.status)
        assertFalse(finalRepl2.feeSpent)
        assertEquals(orig2.txHash, finalRepl2.replacedByTxHash)
        db.close()
    }

    @Test
    fun persistsBigIntegerWeiAboveLongMaxPurgesOtherAddressesAndDeletesDatabase() {
        val ctx = context()
        BaseDatabase.closeAndDeleteDatabase(ctx)
        val db = BaseDatabase.getInstance(ctx)
        val ledger = BasePaymentLedger(db, nowMs = { 50_000L })

        val fifteenEthWei = BigInteger("15000000000000000000")
        assertTrue(fifteenEthWei > BigInteger.valueOf(Long.MAX_VALUE))

        val recA = ledger.createSubmitting(
            signedRecord(
                privateKeyHex = KEY_A_HEX,
                fromAddr = ADDR_A,
                asset = AssetId.ETH_BASE,
                kind = BaseSendKind.TIP,
                amountUnits = fifteenEthWei,
                nonce = BigInteger.valueOf(9L),
                peerPubkey = "ab".repeat(32),
                postId = "cd".repeat(32),
                createdAtMs = 50_000L
            )
        )
        val recB = ledger.createSubmitting(
            signedRecord(
                privateKeyHex = KEY_B_HEX,
                fromAddr = ADDR_B,
                asset = AssetId.USDC_BASE,
                kind = BaseSendKind.CHAT_PAY,
                amountUnits = BigInteger.valueOf(2_500_000L),
                nonce = BigInteger.ZERO,
                createdAtMs = 51_000L
            )
        )

        val loadedA = ledger.getByTxHash(recA.txHash)
        assertNotNull(loadedA)
        assertEquals(fifteenEthWei, loadedA!!.amountUnits)
        assertEquals(AssetAmount(AssetId.ETH_BASE, fifteenEthWei), loadedA.amount)
        assertEquals(BaseSendKind.TIP, loadedA.kind)
        assertEquals("ab".repeat(32), loadedA.peerPubkey)
        assertEquals("cd".repeat(32), loadedA.postId)
        assertEquals(recA.rawTxHex, loadedA.rawTxHex)

        ledger.purgeOtherAddresses(ADDR_A)
        assertNotNull(ledger.getByTxHash(recA.txHash))
        assertNull(ledger.getByTxHash(recB.txHash))

        assertTrue(BaseDatabase.closeAndDeleteDatabase(ctx))
        assertFalse(ctx.getDatabasePath(BaseDatabase.DB_NAME).exists())
    }

    @Test
    fun terminalTransitionsWithFeeSpentSucceedWithoutOpenIntermediateAndOpenFeeSpentStillThrows() {
        val db = openInMemoryDb()
        val ledger = BasePaymentLedger(db, nowMs = { 20_000L })

        val row1 = ledger.createSubmitting(signedRecord(nonce = BigInteger.ZERO, createdAtMs = 1_000L))
        val reverted = ledger.transition(row1.txHash, BasePaymentStatus.FAILED) {
            it.copy(feeSpent = true, statusDetail = "reverted on-chain", updatedAtMs = 2_000L)
        }
        assertEquals(BasePaymentStatus.FAILED, reverted.status)
        assertTrue(reverted.feeSpent)
        assertEquals("reverted on-chain", reverted.statusDetail)

        val row2 = ledger.createSubmitting(signedRecord(nonce = BigInteger.ONE, createdAtMs = 3_000L))
        try {
            ledger.transition(row2.txHash, BasePaymentStatus.PENDING) {
                it.copy(feeSpent = true)
            }
            fail("Expected open payment with feeSpent=true to throw")
        } catch (_: IllegalArgumentException) {
        }
        assertEquals(BasePaymentStatus.SUBMITTING, ledger.getByTxHash(row2.txHash)?.status)
        assertFalse(ledger.getByTxHash(row2.txHash)!!.feeSpent)

        ledger.transition(row2.txHash, BasePaymentStatus.PENDING)
        val repl2 = ledger.createReplacement(
            row2.txHash,
            signedRecord(
                nonce = BigInteger.ONE,
                maxPriorityFeePerGas = BigInteger.valueOf(2_000_000L),
                maxFeePerGas = BigInteger.valueOf(24_000_000L),
                createdAtMs = 4_000L
            )
        )
        val winnerFailed = ledger.resolveNonceWinner(
            winningTxHash = repl2.txHash,
            winningStatus = BasePaymentStatus.FAILED,
            feeSpent = true,
            statusDetail = "Transaction reverted on-chain",
            updatedAtMs = 5_000L
        )
        assertEquals(BasePaymentStatus.FAILED, winnerFailed.status)
        assertTrue(winnerFailed.feeSpent)
        val replacedOrig = ledger.getByTxHash(row2.txHash)!!
        assertEquals(BasePaymentStatus.REPLACED, replacedOrig.status)
        assertFalse(replacedOrig.feeSpent)
        assertEquals(repl2.txHash, replacedOrig.replacedByTxHash)
        db.close()
    }

    @Test
    fun createSubmittingReusesCleanFailedRowAndRefusesConfirmedReplacedDroppedAndFeeSpentFailed() {
        val db = openInMemoryDb()
        var clock = 10_000L
        val ledger = BasePaymentLedger(db, nowMs = { clock })

        val firstAttempt = ledger.createSubmitting(
            signedRecord(
                nonce = BigInteger.ZERO,
                kind = BaseSendKind.SEND,
                createdAtMs = 10_000L
            )
        )
        clock = 11_000L
        val failedClean = ledger.transition(firstAttempt.txHash, BasePaymentStatus.FAILED) {
            it.copy(
                feeSpent = false,
                statusDetail = "insufficient funds for gas",
                rebroadcastCount = 2,
                updatedAtMs = 11_000L
            )
        }
        assertEquals(BasePaymentStatus.FAILED, failedClean.status)
        assertFalse(failedClean.feeSpent)

        clock = 25_000L
        val retryAttempt = signedRecord(
            nonce = BigInteger.ZERO,
            kind = BaseSendKind.TIP,
            peerPubkey = "aa".repeat(32),
            postId = "bb".repeat(32),
            createdAtMs = 25_000L
        )
        assertEquals(firstAttempt.txHash, retryAttempt.txHash)

        val reused = ledger.createSubmitting(retryAttempt)
        assertEquals(firstAttempt.txHash, reused.txHash)
        assertEquals(BasePaymentStatus.SUBMITTING, reused.status)
        assertFalse(reused.feeSpent)
        assertNull(reused.statusDetail)
        assertNull(reused.replacedByTxHash)
        assertNull(reused.unknownSinceMs)
        assertNull(reused.belowBaseFeeSinceMs)
        assertEquals(0, reused.rebroadcastCount)
        assertEquals(25_000L, reused.createdAtMs)
        assertEquals(25_000L, reused.updatedAtMs)
        assertEquals(BaseSendKind.TIP, reused.kind)
        assertEquals("aa".repeat(32), reused.peerPubkey)
        assertEquals("bb".repeat(32), reused.postId)
        assertEquals(1, ledger.getAllPayments().size)

        ledger.transition(reused.txHash, BasePaymentStatus.FAILED) { it.copy(feeSpent = false) }
        val otherAtNonce0 = ledger.createSubmitting(
            signedRecord(
                nonce = BigInteger.ZERO,
                toAddr = RECIPIENT_DEAD,
                amountUnits = BigInteger.valueOf(2_000_000L),
                createdAtMs = 26_000L
            )
        )
        try {
            ledger.createSubmitting(retryAttempt.copy(createdAtMs = 27_000L, updatedAtMs = 27_000L))
            fail("Expected retry to fail while another open payment holds nonce 0")
        } catch (_: IllegalStateException) {
        }
        assertEquals(BasePaymentStatus.FAILED, ledger.getByTxHash(reused.txHash)?.status)
        ledger.transition(otherAtNonce0.txHash, BasePaymentStatus.CONFIRMED)

        val revertedRec = signedRecord(nonce = BigInteger.ONE, createdAtMs = 30_000L)
        ledger.createSubmitting(revertedRec)
        ledger.transition(revertedRec.txHash, BasePaymentStatus.FAILED) {
            it.copy(feeSpent = true, statusDetail = "Transaction reverted on-chain", updatedAtMs = 31_000L)
        }
        try {
            ledger.createSubmitting(revertedRec.copy(createdAtMs = 32_000L, updatedAtMs = 32_000L))
            fail("Expected FAILED(feeSpent=true) reuse to fail")
        } catch (_: IllegalStateException) {
        }
        assertEquals(BasePaymentStatus.FAILED, ledger.getByTxHash(revertedRec.txHash)?.status)
        assertTrue(ledger.getByTxHash(revertedRec.txHash)!!.feeSpent)

        val confirmedRec = signedRecord(nonce = BigInteger.valueOf(2L), createdAtMs = 40_000L)
        ledger.createSubmitting(confirmedRec)
        ledger.transition(confirmedRec.txHash, BasePaymentStatus.CONFIRMED)
        try {
            ledger.createSubmitting(confirmedRec.copy(createdAtMs = 41_000L, updatedAtMs = 41_000L))
            fail("Expected CONFIRMED reuse to fail")
        } catch (_: IllegalStateException) {
        }
        assertEquals(BasePaymentStatus.CONFIRMED, ledger.getByTxHash(confirmedRec.txHash)?.status)

        val replacedRec = signedRecord(nonce = BigInteger.valueOf(3L), createdAtMs = 50_000L)
        ledger.createSubmitting(replacedRec)
        ledger.transition(replacedRec.txHash, BasePaymentStatus.REPLACED)
        try {
            ledger.createSubmitting(replacedRec.copy(createdAtMs = 51_000L, updatedAtMs = 51_000L))
            fail("Expected REPLACED reuse to fail")
        } catch (_: IllegalStateException) {
        }
        assertEquals(BasePaymentStatus.REPLACED, ledger.getByTxHash(replacedRec.txHash)?.status)
        try {
            ledger.transition(replacedRec.txHash, BasePaymentStatus.CONFIRMED) {
                it.copy(status = BasePaymentStatus.CONFIRMED, feeSpent = true)
            }
            fail("Expected REPLACED -> CONFIRMED to fail for a row not replaced externally")
        } catch (_: IllegalStateException) {
        }
        assertEquals(BasePaymentStatus.REPLACED, ledger.getByTxHash(replacedRec.txHash)?.status)

        val droppedRec = signedRecord(nonce = BigInteger.valueOf(4L), createdAtMs = 60_000L)
        ledger.createSubmitting(droppedRec)
        ledger.transition(droppedRec.txHash, BasePaymentStatus.DROPPED)
        try {
            ledger.createSubmitting(droppedRec.copy(createdAtMs = 61_000L, updatedAtMs = 61_000L))
            fail("Expected DROPPED reuse to fail")
        } catch (_: IllegalStateException) {
        }
        assertEquals(BasePaymentStatus.DROPPED, ledger.getByTxHash(droppedRec.txHash)?.status)
        db.close()
    }

    @Test
    fun createReplacementReusesCleanFailedReplacementAndRefusesFeeSpentOrTerminal() {
        val db = openInMemoryDb()
        var clock = 10_000L
        val ledger = BasePaymentLedger(db, nowMs = { clock })

        val original = ledger.createSubmitting(
            signedRecord(
                nonce = BigInteger.valueOf(5L),
                amountUnits = BigInteger.valueOf(3_000_000L),
                maxPriorityFeePerGas = BigInteger.valueOf(1_000_000L),
                maxFeePerGas = BigInteger.valueOf(10_000_000L),
                createdAtMs = 10_000L
            )
        )
        ledger.transition(original.txHash, BasePaymentStatus.PENDING)

        val replFirst = signedRecord(
            nonce = BigInteger.valueOf(5L),
            amountUnits = BigInteger.valueOf(3_000_000L),
            maxPriorityFeePerGas = BigInteger.valueOf(1_500_000L),
            maxFeePerGas = BigInteger.valueOf(15_000_000L),
            createdAtMs = 20_000L
        )
        ledger.createReplacement(original.txHash, replFirst)
        clock = 21_000L
        ledger.unlinkFailedReplacement(
            oldTxHash = original.txHash,
            failedReplacementTxHash = replFirst.txHash,
            statusDetail = "insufficient funds",
            updatedAtMs = 21_000L
        )
        assertEquals(BasePaymentStatus.FAILED, ledger.getByTxHash(replFirst.txHash)?.status)
        assertFalse(ledger.getByTxHash(replFirst.txHash)!!.feeSpent)
        assertNull(ledger.getByTxHash(original.txHash)?.replacedByTxHash)

        clock = 30_000L
        val replRetry = replFirst.copy(createdAtMs = 30_000L, updatedAtMs = 30_000L)
        val reusedRepl = ledger.createReplacement(original.txHash, replRetry)
        assertEquals(replFirst.txHash, reusedRepl.txHash)
        assertEquals(BasePaymentStatus.SUBMITTING, reusedRepl.status)
        assertFalse(reusedRepl.feeSpent)
        assertNull(reusedRepl.statusDetail)
        assertEquals(30_000L, reusedRepl.createdAtMs)
        assertEquals(30_000L, reusedRepl.updatedAtMs)
        assertEquals(reusedRepl.txHash, ledger.getByTxHash(original.txHash)?.replacedByTxHash)
        assertEquals(2, ledger.getAllPayments().size)

        ledger.markDropped(reusedRepl.txHash, "dropped", rebroadcastCount = 3, updatedAtMs = 40_000L)
        assertNull(ledger.getByTxHash(original.txHash)?.replacedByTxHash)
        try {
            ledger.createReplacement(original.txHash, replFirst.copy(createdAtMs = 50_000L, updatedAtMs = 50_000L))
            fail("Expected DROPPED replacement reuse to fail")
        } catch (_: IllegalStateException) {
        }
        assertEquals(BasePaymentStatus.DROPPED, ledger.getByTxHash(reusedRepl.txHash)?.status)
        db.close()
    }

    @Test
    fun everBroadcastAndPendingRowsCannotTransitionToDropped() {
        val db = openInMemoryDb()
        val ledger = BasePaymentLedger(db, nowMs = { 10_000L })

        val pendingRow = ledger.createSubmitting(signedRecord(nonce = BigInteger.ZERO))
        ledger.transition(pendingRow.txHash, BasePaymentStatus.PENDING)
        try {
            ledger.markDropped(pendingRow.txHash, "invalid", rebroadcastCount = 3, updatedAtMs = 20_000L)
            fail("Expected PENDING -> DROPPED to fail")
        } catch (_: IllegalStateException) {
        }
        assertEquals(BasePaymentStatus.PENDING, ledger.getByTxHash(pendingRow.txHash)?.status)

        val ambiguousRow = ledger.createSubmitting(signedRecord(nonce = BigInteger.ONE))
        ledger.transition(ambiguousRow.txHash, BasePaymentStatus.SUBMITTING) {
            it.copy(everBroadcast = true, statusDetail = "timeout")
        }
        assertTrue(ledger.getByTxHash(ambiguousRow.txHash)!!.everBroadcast)
        try {
            ledger.markDropped(ambiguousRow.txHash, "invalid", rebroadcastCount = 3, updatedAtMs = 20_000L)
            fail("Expected everBroadcast SUBMITTING -> DROPPED to fail")
        } catch (_: IllegalStateException) {
        }
        assertEquals(BasePaymentStatus.SUBMITTING, ledger.getByTxHash(ambiguousRow.txHash)?.status)

        val neverSentRow = ledger.createSubmitting(signedRecord(nonce = BigInteger.valueOf(2L)))
        val dropped = ledger.markDropped(neverSentRow.txHash, "intrinsic gas too low", rebroadcastCount = 2, updatedAtMs = 20_000L)
        assertEquals(BasePaymentStatus.DROPPED, dropped.status)
        db.close()
    }

    @Test
    fun droppedRowAllowsLateInclusionToConfirmedOrFeeSpentFailedOnly() {
        val db = openInMemoryDb()
        val ledger = BasePaymentLedger(db, nowMs = { 10_000L })

        val rowConfirmed = ledger.createSubmitting(signedRecord(nonce = BigInteger.ZERO))
        ledger.markDropped(rowConfirmed.txHash, "dropped", rebroadcastCount = 2, updatedAtMs = 11_000L)
        val lateConfirmed = ledger.resolveNonceWinner(
            winningTxHash = rowConfirmed.txHash,
            winningStatus = BasePaymentStatus.CONFIRMED,
            feeSpent = true,
            statusDetail = null,
            updatedAtMs = 12_000L
        )
        assertEquals(BasePaymentStatus.CONFIRMED, lateConfirmed.status)
        assertTrue(lateConfirmed.feeSpent)

        val rowReverted = ledger.createSubmitting(signedRecord(nonce = BigInteger.ONE))
        ledger.markDropped(rowReverted.txHash, "dropped", rebroadcastCount = 2, updatedAtMs = 13_000L)
        val lateReverted = ledger.resolveNonceWinner(
            winningTxHash = rowReverted.txHash,
            winningStatus = BasePaymentStatus.FAILED,
            feeSpent = true,
            statusDetail = "Transaction reverted on-chain",
            updatedAtMs = 14_000L
        )
        assertEquals(BasePaymentStatus.FAILED, lateReverted.status)
        assertTrue(lateReverted.feeSpent)

        val rowStillDropped = ledger.createSubmitting(signedRecord(nonce = BigInteger.valueOf(2L)))
        ledger.markDropped(rowStillDropped.txHash, "dropped", rebroadcastCount = 2, updatedAtMs = 15_000L)
        try {
            ledger.transition(rowStillDropped.txHash, BasePaymentStatus.FAILED) { it.copy(feeSpent = false) }
            fail("Expected DROPPED -> FAILED(feeSpent=false) to fail")
        } catch (_: IllegalStateException) {
        }
        for (illegal in listOf(BasePaymentStatus.SUBMITTING, BasePaymentStatus.PENDING, BasePaymentStatus.DROPPED)) {
            try {
                ledger.transition(rowStillDropped.txHash, illegal)
                fail("Expected DROPPED -> $illegal to fail")
            } catch (_: IllegalStateException) {
            }
        }
        try {
            ledger.transition(rowStillDropped.txHash, BasePaymentStatus.REPLACED)
            fail("Expected DROPPED -> REPLACED without replacedByTxHash to fail")
        } catch (_: IllegalArgumentException) {
        }
        assertEquals(BasePaymentStatus.DROPPED, ledger.getByTxHash(rowStillDropped.txHash)?.status)

        val cancelForDropped = ledger.createSubmitting(
            signedRecord(
                toAddr = ADDR_A,
                asset = AssetId.ETH_BASE,
                kind = BaseSendKind.CANCEL,
                amountUnits = BigInteger.ZERO,
                nonce = BigInteger.valueOf(2L),
                gasLimit = BaseConstants.ETH_SEND_MIN_GAS_LIMIT,
                maxPriorityFeePerGas = BigInteger.valueOf(2_000_000L),
                maxFeePerGas = BigInteger.valueOf(20_000_000L),
                cancelOfTxHash = rowStillDropped.txHash
            )
        )
        val cancelWon = ledger.resolveNonceWinner(
            winningTxHash = cancelForDropped.txHash,
            winningStatus = BasePaymentStatus.CONFIRMED,
            feeSpent = true,
            statusDetail = null,
            updatedAtMs = 16_000L
        )
        assertEquals(BasePaymentStatus.CONFIRMED, cancelWon.status)
        val replacedDropped = ledger.getByTxHash(rowStillDropped.txHash)!!
        assertEquals(BasePaymentStatus.REPLACED, replacedDropped.status)
        assertEquals(cancelForDropped.txHash, replacedDropped.replacedByTxHash)
        assertFalse(replacedDropped.feeSpent)
        db.close()
    }

    @Test
    fun highestOpenOrMinedNonceUsesNumericComparisonAndCreateSubmittingRefusesMinedNonce() {
        val db = openInMemoryDb()
        val ledger = BasePaymentLedger(db, nowMs = { 10_000L })

        assertNull(ledger.getHighestOpenOrMinedNonce(ADDR_A))

        val n9 = ledger.createSubmitting(signedRecord(nonce = BigInteger.valueOf(9L)))
        ledger.transition(n9.txHash, BasePaymentStatus.CONFIRMED)
        assertEquals(BigInteger.valueOf(9L), ledger.getHighestOpenOrMinedNonce(ADDR_A))

        val n10 = ledger.createSubmitting(signedRecord(nonce = BigInteger.valueOf(10L)))
        ledger.transition(n10.txHash, BasePaymentStatus.FAILED) { it.copy(feeSpent = true) }
        assertEquals(BigInteger.valueOf(10L), ledger.getHighestOpenOrMinedNonce(ADDR_A))

        val n20 = ledger.createSubmitting(signedRecord(nonce = BigInteger.valueOf(20L)))
        ledger.transition(n20.txHash, BasePaymentStatus.FAILED) { it.copy(feeSpent = false) }
        val n21 = ledger.createSubmitting(signedRecord(nonce = BigInteger.valueOf(21L)))
        ledger.markDropped(n21.txHash, "invalid", rebroadcastCount = 2, updatedAtMs = 11_000L)
        val n22 = ledger.createSubmitting(signedRecord(nonce = BigInteger.valueOf(22L)))
        ledger.transition(n22.txHash, BasePaymentStatus.REPLACED)
        assertEquals(BigInteger.valueOf(10L), ledger.getHighestOpenOrMinedNonce(ADDR_A))

        val conflictAtConfirmed = signedRecord(
            nonce = BigInteger.valueOf(9L),
            toAddr = RECIPIENT_DEAD,
            amountUnits = BigInteger.valueOf(2_000_000L)
        )
        try {
            ledger.createSubmitting(conflictAtConfirmed)
            fail("Expected createSubmitting to refuse nonce already held by CONFIRMED row")
        } catch (e: BaseLedgerNonceConflictException) {
            assertEquals(BigInteger.valueOf(9L), e.nonce)
        }

        val conflictAtReverted = signedRecord(
            nonce = BigInteger.valueOf(10L),
            toAddr = RECIPIENT_DEAD,
            amountUnits = BigInteger.valueOf(2_000_000L)
        )
        try {
            ledger.createSubmitting(conflictAtReverted)
            fail("Expected createSubmitting to refuse nonce already held by FAILED(feeSpent=true) row")
        } catch (e: BaseLedgerNonceConflictException) {
            assertEquals(BigInteger.valueOf(10L), e.nonce)
        }
        db.close()
    }

    @Test
    fun unlinkFailedReplacementRecordsUnderpricedFloorAndNoncePassedRequiresGraceWindow() {
        val db = openInMemoryDb()
        var clock = 10_000L
        val ledger = BasePaymentLedger(db, nowMs = { clock })

        val orig = ledger.createSubmitting(
            signedRecord(
                nonce = BigInteger.ZERO,
                maxPriorityFeePerGas = BigInteger.valueOf(1_000_000L),
                maxFeePerGas = BigInteger.valueOf(10_000_000L),
                createdAtMs = clock
            )
        )
        ledger.transition(orig.txHash, BasePaymentStatus.PENDING) {
            it.copy(belowBaseFeeSinceMs = 12_000L)
        }
        val repl = ledger.createReplacement(
            orig.txHash,
            signedRecord(
                nonce = BigInteger.ZERO,
                maxPriorityFeePerGas = BigInteger.valueOf(2_000_000L),
                maxFeePerGas = BigInteger.valueOf(25_000_000L),
                createdAtMs = 15_000L
            )
        )
        ledger.unlinkFailedReplacement(
            oldTxHash = orig.txHash,
            failedReplacementTxHash = repl.txHash,
            statusDetail = "replacement transaction underpriced",
            updatedAtMs = 16_000L,
            recordUnderpricedFloor = true
        )
        val reloadedOrig = ledger.getByTxHash(orig.txHash)!!
        assertNull(reloadedOrig.replacedByTxHash)
        assertEquals(BigInteger.valueOf(25_000_000L), reloadedOrig.underpricedMaxFeePerGas)
        assertEquals(BigInteger.valueOf(2_000_000L), reloadedOrig.underpricedPriorityFeePerGas)
        assertEquals(12_000L, reloadedOrig.belowBaseFeeSinceMs)

        val c1 = ledger.recordNoncePassedOrReplaceExternally(ADDR_A, BigInteger.ZERO, observedAtMs = 100_000L)
        assertFalse(c1.replaced)
        assertEquals(1, ledger.getByTxHash(orig.txHash)!!.noncePassedChecks)
        assertEquals(100_000L, ledger.getByTxHash(orig.txHash)!!.noncePassedSinceMs)

        ledger.clearNoncePassedObservation(ADDR_A, BigInteger.ZERO, updatedAtMs = 105_000L)
        assertEquals(0, ledger.getByTxHash(orig.txHash)!!.noncePassedChecks)
        assertNull(ledger.getByTxHash(orig.txHash)!!.noncePassedSinceMs)

        val r1 = ledger.recordNoncePassedOrReplaceExternally(ADDR_A, BigInteger.ZERO, observedAtMs = 200_000L)
        assertFalse(r1.replaced)
        val r2 = ledger.recordNoncePassedOrReplaceExternally(ADDR_A, BigInteger.ZERO, observedAtMs = 205_000L)
        assertFalse(r2.replaced)
        val r3TooEarly = ledger.recordNoncePassedOrReplaceExternally(ADDR_A, BigInteger.ZERO, observedAtMs = 219_999L)
        assertFalse(r3TooEarly.replaced)
        assertEquals(BasePaymentStatus.PENDING, ledger.getByTxHash(orig.txHash)!!.status)
        assertEquals(3, ledger.getByTxHash(orig.txHash)!!.noncePassedChecks)

        val r4 = ledger.recordNoncePassedOrReplaceExternally(ADDR_A, BigInteger.ZERO, observedAtMs = 220_000L)
        assertTrue(r4.replaced)
        val replacedOrig = ledger.getByTxHash(orig.txHash)!!
        assertEquals(BasePaymentStatus.REPLACED, replacedOrig.status)
        assertEquals(0, replacedOrig.noncePassedChecks)
        assertNull(replacedOrig.noncePassedSinceMs)
        db.close()
    }

    @Test
    fun databaseUpgradeFromV2ToV3MigratesPaymentsAndMarksPreExistingOpenRowsEverBroadcast() {
        val dbName = "test_base_v2_upgrade_${UUID.randomUUID()}.db"
        val dbFile = context().getDatabasePath(dbName)
        dbFile.parentFile?.mkdirs()

        val submittingRow = signedRecord(nonce = BigInteger.ZERO, status = BasePaymentStatus.SUBMITTING)
        val confirmedRow = signedRecord(nonce = BigInteger.ONE, status = BasePaymentStatus.CONFIRMED)

        var migratedDb: BaseDatabase? = null
        try {
            SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { raw ->
                raw.execSQL(
                    """
                    CREATE TABLE base_payments (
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
                        updated_at_ms INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                raw.execSQL(
                    """
                    CREATE TABLE verified_base_tip_receipts (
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
                for ((row, feeSpentInt) in listOf(submittingRow to 0, confirmedRow to 1)) {
                    raw.execSQL(
                        """
                        INSERT INTO base_payments (
                            tx_hash, chain_id, asset, kind, nonce, raw_tx, from_addr, to_addr,
                            amount_units, gas_limit, max_fee_per_gas, max_priority_fee_per_gas,
                            l1_fee_ceiling_wei, max_fee_wei, status, fee_spent,
                            rebroadcast_count, created_at_ms, updated_at_ms
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?)
                        """.trimIndent(),
                        arrayOf<Any>(
                            row.txHash,
                            row.chainId,
                            row.asset.name,
                            row.kind.name,
                            row.nonce.toString(),
                            row.rawTxHex,
                            row.fromAddr,
                            row.toAddr,
                            row.amountUnits.toString(),
                            row.gasLimit.toString(),
                            row.maxFeePerGas.toString(),
                            row.maxPriorityFeePerGas.toString(),
                            row.l1FeeCeilingWei.toString(),
                            row.maxFeeWei.toString(),
                            row.status.name,
                            feeSpentInt,
                            row.createdAtMs,
                            row.updatedAtMs
                        )
                    )
                }
                raw.version = 2
            }

            migratedDb = BaseDatabase.openAtPathForTests(context(), dbName)
            val loadedSub = migratedDb.getPaymentByTxHash(submittingRow.txHash)!!
            assertEquals(BasePaymentStatus.SUBMITTING, loadedSub.status)
            assertTrue("Pre-existing open v2 rows must fail closed as everBroadcast=true", loadedSub.everBroadcast)
            assertNull(loadedSub.noncePassedSinceMs)
            assertEquals(0, loadedSub.noncePassedChecks)
            assertNull(loadedSub.underpricedMaxFeePerGas)
            assertNull(loadedSub.underpricedPriorityFeePerGas)

            val loadedConf = migratedDb.getPaymentByTxHash(confirmedRow.txHash)!!
            assertEquals(BasePaymentStatus.CONFIRMED, loadedConf.status)
            assertTrue(loadedConf.feeSpent)
            assertFalse(loadedConf.everBroadcast)
            assertNull(loadedSub.cancelOfTxHash)
            assertNull(loadedConf.cancelOfTxHash)
        } finally {
            runCatching { migratedDb?.close() }
            runCatching { context().deleteDatabase(dbName) }
        }
    }

    @Test
    fun databaseUpgradeFromV4ToV5AddsCancelOfTxHashAndPreservesExistingRows() {
        val dbName = "test_base_v4_upgrade_${UUID.randomUUID()}.db"
        val dbFile = context().getDatabasePath(dbName)
        dbFile.parentFile?.mkdirs()

        val pendingRow = signedRecord(nonce = BigInteger.ZERO, status = BasePaymentStatus.PENDING)
        val confirmedRow = signedRecord(nonce = BigInteger.ONE, status = BasePaymentStatus.CONFIRMED)

        var migratedDb: BaseDatabase? = null
        try {
            SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { raw ->
                raw.execSQL(
                    """
                    CREATE TABLE base_payments (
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
                        underpriced_priority_fee_per_gas TEXT
                    )
                    """.trimIndent()
                )
                raw.execSQL(
                    """
                    CREATE TABLE verified_base_tip_receipts (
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
                raw.execSQL(
                    """
                    CREATE TABLE verified_base_chat_payments (
                        tx_id TEXT PRIMARY KEY,
                        asset TEXT NOT NULL,
                        amount_units TEXT NOT NULL,
                        sender_pubkey TEXT NOT NULL,
                        message_id TEXT NOT NULL,
                        checked_at_ms INTEGER NOT NULL,
                        owner_address TEXT NOT NULL
                    )
                    """.trimIndent()
                )
                for ((row, feeSpentInt, everBroadcastInt) in listOf(
                    Triple(pendingRow, 0, 1),
                    Triple(confirmedRow, 1, 1)
                )) {
                    raw.execSQL(
                        """
                        INSERT INTO base_payments (
                            tx_hash, chain_id, asset, kind, nonce, raw_tx, from_addr, to_addr,
                            amount_units, gas_limit, max_fee_per_gas, max_priority_fee_per_gas,
                            l1_fee_ceiling_wei, max_fee_wei, status, fee_spent,
                            rebroadcast_count, created_at_ms, updated_at_ms, ever_broadcast
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?, ?)
                        """.trimIndent(),
                        arrayOf<Any>(
                            row.txHash,
                            row.chainId,
                            row.asset.name,
                            row.kind.name,
                            row.nonce.toString(),
                            row.rawTxHex,
                            row.fromAddr,
                            row.toAddr,
                            row.amountUnits.toString(),
                            row.gasLimit.toString(),
                            row.maxFeePerGas.toString(),
                            row.maxPriorityFeePerGas.toString(),
                            row.l1FeeCeilingWei.toString(),
                            row.maxFeeWei.toString(),
                            row.status.name,
                            feeSpentInt,
                            row.createdAtMs,
                            row.updatedAtMs,
                            everBroadcastInt
                        )
                    )
                }
                raw.version = 4
            }

            migratedDb = BaseDatabase.openAtPathForTests(context(), dbName)
            assertEquals(5, migratedDb.readableDatabase.version)

            val loadedPending = migratedDb.getPaymentByTxHash(pendingRow.txHash)!!
            assertEquals(BasePaymentStatus.PENDING, loadedPending.status)
            assertTrue(loadedPending.everBroadcast)
            assertNull(loadedPending.cancelOfTxHash)

            val loadedConfirmed = migratedDb.getPaymentByTxHash(confirmedRow.txHash)!!
            assertEquals(BasePaymentStatus.CONFIRMED, loadedConfirmed.status)
            assertTrue(loadedConfirmed.feeSpent)
            assertNull(loadedConfirmed.cancelOfTxHash)

            val ledger = BasePaymentLedger(migratedDb, nowMs = { 5_000L })
            val cancelRow = signedRecord(
                toAddr = ADDR_A,
                asset = AssetId.ETH_BASE,
                kind = BaseSendKind.CANCEL,
                amountUnits = BigInteger.ZERO,
                nonce = BigInteger.ZERO,
                gasLimit = BaseConstants.ETH_SEND_MIN_GAS_LIMIT,
                maxPriorityFeePerGas = BigInteger.valueOf(2_000_000L),
                maxFeePerGas = BigInteger.valueOf(20_000_000L),
                cancelOfTxHash = pendingRow.txHash,
                createdAtMs = 5_000L
            )
            ledger.createSubmitting(cancelRow)
            val reloadedCancel = ledger.getByTxHash(cancelRow.txHash)!!
            assertEquals(BaseSendKind.CANCEL, reloadedCancel.kind)
            assertEquals(AssetId.ETH_BASE, reloadedCancel.asset)
            assertEquals(BigInteger.ZERO, reloadedCancel.amountUnits)
            assertEquals(ADDR_A, reloadedCancel.toAddr)
            assertEquals(pendingRow.txHash, reloadedCancel.cancelOfTxHash)
        } finally {
            runCatching { migratedDb?.close() }
            runCatching { context().deleteDatabase(dbName) }
        }
    }

    @Test
    fun cancelRecordInitValidationAndCreateSubmittingGuards() {
        val db = openInMemoryDb()
        val ledger = BasePaymentLedger(db, nowMs = { 10_000L })

        val original = ledger.createSubmitting(signedRecord(nonce = BigInteger.ZERO))
        ledger.transition(original.txHash, BasePaymentStatus.PENDING)

        val validCancel = signedRecord(
            toAddr = ADDR_A,
            asset = AssetId.ETH_BASE,
            kind = BaseSendKind.CANCEL,
            amountUnits = BigInteger.ZERO,
            nonce = BigInteger.ZERO,
            gasLimit = BaseConstants.ETH_SEND_MIN_GAS_LIMIT,
            maxPriorityFeePerGas = BigInteger.valueOf(2_000_000L),
            maxFeePerGas = BigInteger.valueOf(20_000_000L),
            cancelOfTxHash = original.txHash
        )

        for (kind in listOf(BaseSendKind.SEND, BaseSendKind.TIP, BaseSendKind.CHAT_PAY)) {
            assertThrowsIllegalArgument {
                original.copy(kind = kind, amountUnits = BigInteger.ZERO)
            }
            assertThrowsIllegalArgument {
                original.copy(kind = kind, cancelOfTxHash = validCancel.txHash)
            }
        }

        assertThrowsIllegalArgument {
            validCancel.copy(asset = AssetId.USDC_BASE)
        }
        assertThrowsIllegalArgument {
            validCancel.copy(amountUnits = BigInteger.ONE)
        }
        assertThrowsIllegalArgument {
            validCancel.copy(toAddr = RECIPIENT_V)
        }
        assertThrowsIllegalArgument {
            validCancel.copy(cancelOfTxHash = null)
        }
        assertThrowsIllegalArgument {
            validCancel.copy(cancelOfTxHash = "not-a-hash")
        }
        assertThrowsIllegalArgument {
            validCancel.copy(cancelOfTxHash = validCancel.txHash)
        }

        val missingTargetCancel = validCancel.copy(cancelOfTxHash = "0x" + "ab".repeat(32))
        try {
            ledger.createSubmitting(missingTargetCancel)
            fail("Expected missing cancel target to fail")
        } catch (_: IllegalStateException) {
        }
        val wrongNonceCancel = signedRecord(
            toAddr = ADDR_A,
            asset = AssetId.ETH_BASE,
            kind = BaseSendKind.CANCEL,
            amountUnits = BigInteger.ZERO,
            nonce = BigInteger.ONE,
            gasLimit = BaseConstants.ETH_SEND_MIN_GAS_LIMIT,
            maxPriorityFeePerGas = BigInteger.valueOf(2_000_000L),
            maxFeePerGas = BigInteger.valueOf(20_000_000L),
            cancelOfTxHash = original.txHash
        )
        assertThrowsIllegalArgument {
            ledger.createSubmitting(wrongNonceCancel)
        }

        val storedCancel = ledger.createSubmitting(validCancel)
        assertEquals(original.txHash, storedCancel.cancelOfTxHash)
        assertEquals(original.txHash, ledger.getByTxHash(validCancel.txHash)?.cancelOfTxHash)

        val secondCancel = signedRecord(
            toAddr = ADDR_A,
            asset = AssetId.ETH_BASE,
            kind = BaseSendKind.CANCEL,
            amountUnits = BigInteger.ZERO,
            nonce = BigInteger.ZERO,
            gasLimit = BaseConstants.ETH_SEND_MIN_GAS_LIMIT,
            maxPriorityFeePerGas = BigInteger.valueOf(3_000_000L),
            maxFeePerGas = BigInteger.valueOf(25_000_000L),
            cancelOfTxHash = original.txHash
        )
        try {
            ledger.createSubmitting(secondCancel)
            fail("Expected second open CANCEL at same nonce to fail")
        } catch (e: BaseLedgerNonceConflictException) {
            assertEquals(BigInteger.ZERO, e.nonce)
        }
        db.close()
    }

    @Test
    fun cancelRefusedOnceAnySiblingAtTheNonceIsReplacedAndForNeverBroadcastOpenTarget() {
        val dropped = signedRecord(nonce = BigInteger.ZERO, status = BasePaymentStatus.SUBMITTING)
            .copy(status = BasePaymentStatus.DROPPED)
        val replacedCancel = signedRecord(
            toAddr = ADDR_A,
            asset = AssetId.ETH_BASE,
            kind = BaseSendKind.CANCEL,
            amountUnits = BigInteger.ZERO,
            nonce = BigInteger.ZERO,
            gasLimit = BaseConstants.ETH_SEND_MIN_GAS_LIMIT,
            maxPriorityFeePerGas = BigInteger.valueOf(2_000_000L),
            maxFeePerGas = BigInteger.valueOf(20_000_000L),
            status = BasePaymentStatus.PENDING,
            cancelOfTxHash = dropped.txHash
        ).copy(status = BasePaymentStatus.REPLACED, statusDetail = BaseWalletEngine.EXTERNAL_REPLACEMENT_DETAIL)
        assertTrue(BaseCancelPolicy.canOfferCancel(dropped, ADDR_A, listOf(dropped)))
        assertFalse(BaseCancelPolicy.canOfferCancel(dropped, ADDR_A, listOf(dropped, replacedCancel)))
        val pendingOriginal = dropped.copy(status = BasePaymentStatus.PENDING, everBroadcast = true)
        assertFalse(BaseCancelPolicy.canOfferCancel(pendingOriginal, ADDR_A, listOf(pendingOriginal, replacedCancel)))

        val db = openInMemoryDb()
        val ledger = BasePaymentLedger(db, nowMs = { 10_000L })
        val neverSent = ledger.createSubmitting(signedRecord(nonce = BigInteger.ZERO))
        val cancelForNeverSent = signedRecord(
            toAddr = ADDR_A,
            asset = AssetId.ETH_BASE,
            kind = BaseSendKind.CANCEL,
            amountUnits = BigInteger.ZERO,
            nonce = BigInteger.ZERO,
            gasLimit = BaseConstants.ETH_SEND_MIN_GAS_LIMIT,
            maxPriorityFeePerGas = BigInteger.valueOf(2_000_000L),
            maxFeePerGas = BigInteger.valueOf(20_000_000L),
            cancelOfTxHash = neverSent.txHash
        )
        try {
            ledger.createSubmitting(cancelForNeverSent)
            fail("Expected a cancel for a never-broadcast open row to be refused")
        } catch (_: IllegalStateException) {
        }
        assertNull(ledger.getByTxHash(cancelForNeverSent.txHash))
    }

    @Test
    fun cancelPolicyLocalEligibilityCoversEveryCase() {
        val origSubmittingNeverSent = signedRecord(nonce = BigInteger.ZERO, status = BasePaymentStatus.SUBMITTING)
        val origSubmittingSent = origSubmittingNeverSent.copy(everBroadcast = true)
        val origPending = origSubmittingNeverSent.copy(status = BasePaymentStatus.PENDING, everBroadcast = true)
        val origConfirmed = origSubmittingNeverSent.copy(status = BasePaymentStatus.CONFIRMED, feeSpent = true)
        val origReplaced = origSubmittingNeverSent.copy(status = BasePaymentStatus.REPLACED)
        val origFailedClean = origSubmittingNeverSent.copy(status = BasePaymentStatus.FAILED, feeSpent = false)
        val origFailedMined = origSubmittingNeverSent.copy(status = BasePaymentStatus.FAILED, feeSpent = true)
        val origDropped = origSubmittingNeverSent.copy(status = BasePaymentStatus.DROPPED)

        val openCancel = signedRecord(
            toAddr = ADDR_A,
            asset = AssetId.ETH_BASE,
            kind = BaseSendKind.CANCEL,
            amountUnits = BigInteger.ZERO,
            nonce = BigInteger.ZERO,
            gasLimit = BaseConstants.ETH_SEND_MIN_GAS_LIMIT,
            maxPriorityFeePerGas = BigInteger.valueOf(2_000_000L),
            maxFeePerGas = BigInteger.valueOf(20_000_000L),
            status = BasePaymentStatus.PENDING,
            cancelOfTxHash = origPending.txHash
        ).copy(everBroadcast = true)
        val failedCancel = openCancel.copy(status = BasePaymentStatus.FAILED, feeSpent = false)
        val foreignPending = signedRecord(
            privateKeyHex = KEY_B_HEX,
            fromAddr = ADDR_B,
            nonce = BigInteger.ZERO,
            status = BasePaymentStatus.PENDING
        ).copy(everBroadcast = true)

        assertTrue(BaseCancelPolicy.canOfferCancel(origSubmittingSent, ADDR_A, listOf(origSubmittingSent)))
        assertTrue(BaseCancelPolicy.canOfferCancel(origPending, ADDR_A, listOf(origPending)))
        assertTrue(BaseCancelPolicy.canOfferCancel(origDropped, ADDR_A, listOf(origDropped)))
        assertTrue(BaseCancelPolicy.canOfferCancel(origPending, ADDR_A, listOf(origPending, failedCancel)))

        assertFalse(BaseCancelPolicy.canOfferCancel(origSubmittingNeverSent, ADDR_A, listOf(origSubmittingNeverSent)))
        assertEquals(
            BaseCancelEligibility.Ineligible(BaseCancelPolicy.NEVER_BROADCAST_MESSAGE),
            BaseCancelPolicy.evaluateLocal(origSubmittingNeverSent, ADDR_A, listOf(origSubmittingNeverSent))
        )
        assertFalse(BaseCancelPolicy.canOfferCancel(origPending, null, listOf(origPending)))
        assertFalse(BaseCancelPolicy.canOfferCancel(foreignPending, ADDR_A, listOf(foreignPending)))
        assertEquals(
            BaseCancelEligibility.Ineligible(BaseCancelPolicy.NOT_OWN_PAYMENT_MESSAGE),
            BaseCancelPolicy.evaluateLocal(foreignPending, ADDR_A, listOf(foreignPending))
        )
        assertFalse(BaseCancelPolicy.canOfferCancel(openCancel, ADDR_A, listOf(origPending, openCancel)))
        assertEquals(
            BaseCancelEligibility.Ineligible(BaseCancelPolicy.CANNOT_CANCEL_A_CANCEL_MESSAGE),
            BaseCancelPolicy.evaluateLocal(openCancel, ADDR_A, listOf(origPending, openCancel))
        )
        assertFalse(BaseCancelPolicy.canOfferCancel(origPending, ADDR_A, listOf(origPending, openCancel)))
        assertEquals(
            BaseCancelEligibility.Ineligible(BaseCancelPolicy.CANCEL_ALREADY_OPEN_MESSAGE),
            BaseCancelPolicy.evaluateLocal(origPending, ADDR_A, listOf(origPending, openCancel))
        )
        for (terminal in listOf(origConfirmed, origReplaced, origFailedClean, origFailedMined)) {
            assertFalse("Expected terminal ${terminal.status} to be ineligible", BaseCancelPolicy.canOfferCancel(terminal, ADDR_A, listOf(terminal)))
        }
        val minedSibling = signedRecord(
            nonce = BigInteger.ZERO,
            maxPriorityFeePerGas = BigInteger.valueOf(3_000_000L),
            maxFeePerGas = BigInteger.valueOf(30_000_000L),
            status = BasePaymentStatus.CONFIRMED
        ).copy(feeSpent = true)
        assertFalse(BaseCancelPolicy.canOfferCancel(origDropped, ADDR_A, listOf(origDropped, minedSibling)))
    }

    @Test
    fun paymentStatusLabelsShowsCancelledOnlyWhenReplacedByConfirmedCancel() {
        val orig = signedRecord(nonce = BigInteger.ZERO, status = BasePaymentStatus.PENDING)
        val cancelConfirmed = signedRecord(
            toAddr = ADDR_A,
            asset = AssetId.ETH_BASE,
            kind = BaseSendKind.CANCEL,
            amountUnits = BigInteger.ZERO,
            nonce = BigInteger.ZERO,
            gasLimit = BaseConstants.ETH_SEND_MIN_GAS_LIMIT,
            maxPriorityFeePerGas = BigInteger.valueOf(2_000_000L),
            maxFeePerGas = BigInteger.valueOf(20_000_000L),
            status = BasePaymentStatus.CONFIRMED,
            cancelOfTxHash = orig.txHash
        ).copy(feeSpent = true)
        val origReplacedByCancel = orig.copy(
            status = BasePaymentStatus.REPLACED,
            replacedByTxHash = cancelConfirmed.txHash
        )

        assertEquals(
            BasePaymentLabels.CANCELLED_LABEL,
            BasePaymentLabels.statusLabel(origReplacedByCancel, listOf(origReplacedByCancel, cancelConfirmed))
        )
        assertEquals(
            BasePaymentStatus.CONFIRMED.label,
            BasePaymentLabels.statusLabel(cancelConfirmed, listOf(origReplacedByCancel, cancelConfirmed))
        )

        val feeBumpConfirmed = signedRecord(
            nonce = BigInteger.ZERO,
            maxPriorityFeePerGas = BigInteger.valueOf(2_000_000L),
            maxFeePerGas = BigInteger.valueOf(20_000_000L),
            status = BasePaymentStatus.CONFIRMED
        ).copy(feeSpent = true)
        val origReplacedByBump = orig.copy(
            status = BasePaymentStatus.REPLACED,
            replacedByTxHash = feeBumpConfirmed.txHash
        )
        assertEquals(
            BasePaymentStatus.REPLACED.label,
            BasePaymentLabels.statusLabel(origReplacedByBump, listOf(origReplacedByBump, feeBumpConfirmed))
        )

        val origReplacedExternally = orig.copy(status = BasePaymentStatus.REPLACED, replacedByTxHash = null)
        assertEquals(
            BasePaymentStatus.REPLACED.label,
            BasePaymentLabels.statusLabel(origReplacedExternally, listOf(origReplacedExternally))
        )

        val cancelReverted = cancelConfirmed.copy(status = BasePaymentStatus.FAILED, feeSpent = true)
        assertEquals(
            BasePaymentStatus.REPLACED.label,
            BasePaymentLabels.statusLabel(origReplacedByCancel, listOf(origReplacedByCancel, cancelReverted))
        )

        val origConfirmed = orig.copy(status = BasePaymentStatus.CONFIRMED, feeSpent = true)
        val cancelReplacedByOrig = cancelConfirmed.copy(
            status = BasePaymentStatus.REPLACED,
            replacedByTxHash = origConfirmed.txHash,
            feeSpent = false
        )
        assertEquals(
            BasePaymentStatus.REPLACED.label,
            BasePaymentLabels.statusLabel(cancelReplacedByOrig, listOf(origConfirmed, cancelReplacedByOrig))
        )
    }

    @Test
    fun pendingCommitmentsKeepsOriginalAndCancelFeesTogetherAndBumpCancelFeeUsesExactCeil() {
        assertEquals(BigInteger.ZERO, BasePaymentLedger.bumpCancelFee(BigInteger.ZERO))
        assertEquals(BigInteger.valueOf(2L), BasePaymentLedger.bumpCancelFee(BigInteger.ONE))
        assertEquals(BigInteger.valueOf(8L), BasePaymentLedger.bumpCancelFee(BigInteger.valueOf(7L)))
        assertEquals(BigInteger.valueOf(9L), BasePaymentLedger.bumpCancelFee(BigInteger.valueOf(8L)))
        assertEquals(BigInteger.valueOf(11L), BasePaymentLedger.bumpCancelFee(BigInteger.valueOf(9L)))
        assertEquals(BigInteger.valueOf(113L), BasePaymentLedger.bumpCancelFee(BigInteger.valueOf(100L)))

        val ethAmount = BigInteger.valueOf(500_000_000_000_000L)
        val ethOrig = signedRecord(
            toAddr = RECIPIENT_V,
            asset = AssetId.ETH_BASE,
            kind = BaseSendKind.SEND,
            amountUnits = ethAmount,
            nonce = BigInteger.ZERO,
            gasLimit = BigInteger.valueOf(21_000L),
            maxPriorityFeePerGas = BigInteger.valueOf(1_000_000L),
            maxFeePerGas = BigInteger.valueOf(12_000_000L),
            status = BasePaymentStatus.PENDING
        )
        val ethCancel = signedRecord(
            toAddr = ADDR_A,
            asset = AssetId.ETH_BASE,
            kind = BaseSendKind.CANCEL,
            amountUnits = BigInteger.ZERO,
            nonce = BigInteger.ZERO,
            gasLimit = BaseConstants.ETH_SEND_MIN_GAS_LIMIT,
            maxPriorityFeePerGas = BigInteger.valueOf(2_000_000L),
            maxFeePerGas = BigInteger.valueOf(20_000_000L),
            status = BasePaymentStatus.PENDING,
            cancelOfTxHash = ethOrig.txHash
        )
        val ethCancelBump = signedRecord(
            toAddr = ADDR_A,
            asset = AssetId.ETH_BASE,
            kind = BaseSendKind.CANCEL,
            amountUnits = BigInteger.ZERO,
            nonce = BigInteger.ZERO,
            gasLimit = BaseConstants.ETH_SEND_MIN_GAS_LIMIT,
            maxPriorityFeePerGas = BigInteger.valueOf(3_000_000L),
            maxFeePerGas = BigInteger.valueOf(30_000_000L),
            status = BasePaymentStatus.PENDING,
            cancelOfTxHash = ethOrig.txHash
        )
        val ethCommit = BasePaymentLedger.pendingCommitments(listOf(ethOrig, ethCancel))
        assertEquals(BigInteger.ZERO, ethCommit.pendingUsdcUnits)
        assertEquals(ethAmount, ethCommit.pendingEthPrincipalWei)
        assertEquals(ethOrig.maxFeeWei.add(ethCancel.maxFeeWei), ethCommit.pendingEthFeeWei)
        assertEquals(ethAmount.add(ethOrig.maxFeeWei).add(ethCancel.maxFeeWei), ethCommit.totalPendingEthWei)

        val ethWithCancelBump = BasePaymentLedger.pendingCommitments(listOf(ethOrig, ethCancel, ethCancelBump))
        assertEquals(ethAmount, ethWithCancelBump.pendingEthPrincipalWei)
        assertEquals(ethOrig.maxFeeWei.add(ethCancelBump.maxFeeWei), ethWithCancelBump.pendingEthFeeWei)

        val usdcAmount = BigInteger.valueOf(5_000_000L)
        val usdcOrig = signedRecord(
            toAddr = RECIPIENT_V,
            asset = AssetId.USDC_BASE,
            kind = BaseSendKind.SEND,
            amountUnits = usdcAmount,
            nonce = BigInteger.ONE,
            status = BasePaymentStatus.PENDING
        )
        val usdcCancel = signedRecord(
            toAddr = ADDR_A,
            asset = AssetId.ETH_BASE,
            kind = BaseSendKind.CANCEL,
            amountUnits = BigInteger.ZERO,
            nonce = BigInteger.ONE,
            gasLimit = BaseConstants.ETH_SEND_MIN_GAS_LIMIT,
            maxPriorityFeePerGas = BigInteger.valueOf(2_000_000L),
            maxFeePerGas = BigInteger.valueOf(20_000_000L),
            status = BasePaymentStatus.PENDING,
            cancelOfTxHash = usdcOrig.txHash
        )
        val usdcCommit = BasePaymentLedger.pendingCommitments(listOf(usdcOrig, usdcCancel))
        assertEquals(usdcAmount, usdcCommit.pendingUsdcUnits)
        assertEquals(BigInteger.ZERO, usdcCommit.pendingEthPrincipalWei)
        assertEquals(usdcOrig.maxFeeWei.add(usdcCancel.maxFeeWei), usdcCommit.pendingEthFeeWei)
    }

    @Test
    fun lateCancelReceiptAfterExternalReplacementLinksAndSealsOriginal() {
        val db = openInMemoryDb()
        var clock = 10_000L
        val ledger = BasePaymentLedger(db, nowMs = { clock })

        val original = ledger.createSubmitting(
            signedRecord(
                nonce = BigInteger.ZERO,
                maxPriorityFeePerGas = BigInteger.valueOf(1_000_000L),
                maxFeePerGas = BigInteger.valueOf(12_000_000L),
                createdAtMs = clock
            )
        )
        ledger.transition(original.txHash, BasePaymentStatus.PENDING)

        clock = 11_000L
        val cancel = ledger.createSubmitting(
            signedRecord(
                toAddr = ADDR_A,
                asset = AssetId.ETH_BASE,
                kind = BaseSendKind.CANCEL,
                amountUnits = BigInteger.ZERO,
                nonce = BigInteger.ZERO,
                gasLimit = BaseConstants.ETH_SEND_MIN_GAS_LIMIT,
                maxPriorityFeePerGas = BigInteger.valueOf(2_000_000L),
                maxFeePerGas = BigInteger.valueOf(20_000_000L),
                createdAtMs = clock,
                cancelOfTxHash = original.txHash
            )
        )
        ledger.transition(cancel.txHash, BasePaymentStatus.PENDING)

        clock = 40_000L
        val externalResult = ledger.recordNoncePassedOrReplaceExternally(
            fromAddress = ADDR_A,
            nonce = BigInteger.ZERO,
            observedAtMs = clock,
            minChecks = 1,
            minGraceMs = 0L
        )
        assertTrue(externalResult.replaced)
        assertEquals(2, externalResult.rows.size)
        val extOriginal = ledger.getByTxHash(original.txHash)!!
        val extCancel = ledger.getByTxHash(cancel.txHash)!!
        assertEquals(BasePaymentStatus.REPLACED, extOriginal.status)
        assertEquals(BaseWalletEngine.EXTERNAL_REPLACEMENT_DETAIL, extOriginal.statusDetail)
        assertNull(extOriginal.replacedByTxHash)
        assertEquals(BasePaymentStatus.REPLACED, extCancel.status)
        assertEquals(BaseWalletEngine.EXTERNAL_REPLACEMENT_DETAIL, extCancel.statusDetail)
        assertNull(extCancel.replacedByTxHash)

        clock = 50_000L
        val resolvedCancel = ledger.resolveNonceWinner(
            winningTxHash = cancel.txHash,
            winningStatus = BasePaymentStatus.CONFIRMED,
            feeSpent = true,
            statusDetail = null,
            updatedAtMs = clock
        )
        assertEquals(BasePaymentStatus.CONFIRMED, resolvedCancel.status)
        assertTrue(resolvedCancel.feeSpent)
        assertNull(resolvedCancel.replacedByTxHash)

        val finalCancel = ledger.getByTxHash(cancel.txHash)!!
        val finalOriginal = ledger.getByTxHash(original.txHash)!!
        assertEquals(BasePaymentStatus.CONFIRMED, finalCancel.status)
        assertTrue(finalCancel.feeSpent)
        assertEquals(BasePaymentStatus.REPLACED, finalOriginal.status)
        assertEquals(cancel.txHash, finalOriginal.replacedByTxHash)
        assertFalse(finalOriginal.feeSpent)
        assertNotEquals(BaseWalletEngine.EXTERNAL_REPLACEMENT_DETAIL, finalOriginal.statusDetail)
        assertEquals("Replaced by ${cancel.txHash}", finalOriginal.statusDetail)

        val rows = ledger.getPaymentsForNonce(ADDR_A, BigInteger.ZERO)
        assertEquals(
            BasePaymentLabels.CANCELLED_LABEL,
            BasePaymentLabels.statusLabel(finalOriginal, rows)
        )

        try {
            ledger.transition(original.txHash, BasePaymentStatus.CONFIRMED)
            fail("Expected transition(original, CONFIRMED) to throw after cancel confirmed")
        } catch (_: IllegalStateException) {
        }
        assertEquals(finalOriginal, ledger.getByTxHash(original.txHash))
        assertEquals(finalCancel, ledger.getByTxHash(cancel.txHash))

        try {
            ledger.resolveNonceWinner(
                winningTxHash = original.txHash,
                winningStatus = BasePaymentStatus.CONFIRMED,
                feeSpent = true,
                updatedAtMs = 60_000L
            )
            fail("Expected resolveNonceWinner(original, CONFIRMED) to throw after cancel confirmed")
        } catch (_: IllegalStateException) {
        }
        assertEquals(finalOriginal, ledger.getByTxHash(original.txHash))
        assertEquals(finalCancel, ledger.getByTxHash(cancel.txHash))

        clock = 70_000L
        val orig1 = ledger.createSubmitting(
            signedRecord(
                nonce = BigInteger.ONE,
                maxPriorityFeePerGas = BigInteger.valueOf(1_000_000L),
                maxFeePerGas = BigInteger.valueOf(10_000_000L),
                createdAtMs = clock
            )
        )
        ledger.transition(orig1.txHash, BasePaymentStatus.PENDING)
        clock = 71_000L
        val origBump1 = ledger.createReplacement(
            orig1.txHash,
            signedRecord(
                nonce = BigInteger.ONE,
                maxPriorityFeePerGas = BigInteger.valueOf(2_000_000L),
                maxFeePerGas = BigInteger.valueOf(20_000_000L),
                createdAtMs = clock
            )
        )
        ledger.transition(origBump1.txHash, BasePaymentStatus.PENDING)
        clock = 72_000L
        val cancel1 = ledger.createSubmitting(
            signedRecord(
                toAddr = ADDR_A,
                asset = AssetId.ETH_BASE,
                kind = BaseSendKind.CANCEL,
                amountUnits = BigInteger.ZERO,
                nonce = BigInteger.ONE,
                gasLimit = BaseConstants.ETH_SEND_MIN_GAS_LIMIT,
                maxPriorityFeePerGas = BigInteger.valueOf(3_000_000L),
                maxFeePerGas = BigInteger.valueOf(30_000_000L),
                createdAtMs = clock,
                cancelOfTxHash = origBump1.txHash
            )
        )
        ledger.transition(cancel1.txHash, BasePaymentStatus.PENDING)

        clock = 100_000L
        val externalResult1 = ledger.recordNoncePassedOrReplaceExternally(
            fromAddress = ADDR_A,
            nonce = BigInteger.ONE,
            observedAtMs = clock,
            minChecks = 1,
            minGraceMs = 0L
        )
        assertTrue(externalResult1.replaced)
        assertEquals(origBump1.txHash, ledger.getByTxHash(orig1.txHash)?.replacedByTxHash)

        clock = 110_000L
        ledger.resolveNonceWinner(
            winningTxHash = cancel1.txHash,
            winningStatus = BasePaymentStatus.CONFIRMED,
            feeSpent = true,
            statusDetail = null,
            updatedAtMs = clock
        )
        val rows1 = ledger.getPaymentsForNonce(ADDR_A, BigInteger.ONE)
        for (txHash in listOf(orig1.txHash, origBump1.txHash)) {
            val row = ledger.getByTxHash(txHash)!!
            assertEquals(BasePaymentStatus.REPLACED, row.status)
            assertEquals(cancel1.txHash, row.replacedByTxHash)
            assertFalse(row.feeSpent)
            assertEquals("Replaced by ${cancel1.txHash}", row.statusDetail)
            assertEquals(BasePaymentLabels.CANCELLED_LABEL, BasePaymentLabels.statusLabel(row, rows1))
        }
        db.close()
    }

    @Test
    fun minedSiblingBlocksSecondRowAtSameNonceFromBecomingConfirmedOrFeeSpentFailed() {
        val db = openInMemoryDb()
        var clock = 10_000L
        val ledger = BasePaymentLedger(db, nowMs = { clock })

        val orig0 = ledger.createSubmitting(
            signedRecord(
                nonce = BigInteger.ZERO,
                maxPriorityFeePerGas = BigInteger.valueOf(1_000_000L),
                maxFeePerGas = BigInteger.valueOf(10_000_000L),
                createdAtMs = clock
            )
        )
        ledger.transition(orig0.txHash, BasePaymentStatus.PENDING)
        val repl0 = ledger.createReplacement(
            orig0.txHash,
            signedRecord(
                nonce = BigInteger.ZERO,
                maxPriorityFeePerGas = BigInteger.valueOf(2_000_000L),
                maxFeePerGas = BigInteger.valueOf(20_000_000L),
                createdAtMs = 11_000L
            )
        )
        ledger.transition(orig0.txHash, BasePaymentStatus.CONFIRMED)

        try {
            ledger.transition(repl0.txHash, BasePaymentStatus.CONFIRMED)
            fail("Expected open sibling -> CONFIRMED to throw BaseLedgerNonceConflictException")
        } catch (e: BaseLedgerNonceConflictException) {
            assertEquals(BigInteger.ZERO, e.nonce)
        }
        assertEquals(BasePaymentStatus.SUBMITTING, ledger.getByTxHash(repl0.txHash)?.status)

        try {
            ledger.transition(repl0.txHash, BasePaymentStatus.FAILED) { it.copy(feeSpent = true) }
            fail("Expected open sibling -> FAILED(feeSpent=true) to throw BaseLedgerNonceConflictException")
        } catch (e: BaseLedgerNonceConflictException) {
            assertEquals(BigInteger.ZERO, e.nonce)
        }
        assertEquals(BasePaymentStatus.SUBMITTING, ledger.getByTxHash(repl0.txHash)?.status)

        try {
            ledger.resolveNonceWinner(repl0.txHash, BasePaymentStatus.CONFIRMED, feeSpent = true)
            fail("Expected resolveNonceWinner on open sibling to throw BaseLedgerNonceConflictException")
        } catch (e: BaseLedgerNonceConflictException) {
            assertEquals(BigInteger.ZERO, e.nonce)
        }
        assertEquals(BasePaymentStatus.SUBMITTING, ledger.getByTxHash(repl0.txHash)?.status)
        assertEquals(BasePaymentStatus.CONFIRMED, ledger.getByTxHash(orig0.txHash)?.status)

        val dropped1 = ledger.createSubmitting(signedRecord(nonce = BigInteger.ONE, createdAtMs = 12_000L))
        ledger.markDropped(dropped1.txHash, "dropped", rebroadcastCount = 2, updatedAtMs = 13_000L)
        val cancel1 = ledger.createSubmitting(
            signedRecord(
                toAddr = ADDR_A,
                asset = AssetId.ETH_BASE,
                kind = BaseSendKind.CANCEL,
                amountUnits = BigInteger.ZERO,
                nonce = BigInteger.ONE,
                gasLimit = BaseConstants.ETH_SEND_MIN_GAS_LIMIT,
                maxPriorityFeePerGas = BigInteger.valueOf(2_000_000L),
                maxFeePerGas = BigInteger.valueOf(20_000_000L),
                createdAtMs = 14_000L,
                cancelOfTxHash = dropped1.txHash
            )
        )
        ledger.transition(cancel1.txHash, BasePaymentStatus.CONFIRMED)

        try {
            ledger.transition(dropped1.txHash, BasePaymentStatus.CONFIRMED)
            fail("Expected DROPPED sibling -> CONFIRMED to throw BaseLedgerNonceConflictException")
        } catch (e: BaseLedgerNonceConflictException) {
            assertEquals(BigInteger.ONE, e.nonce)
        }
        assertEquals(BasePaymentStatus.DROPPED, ledger.getByTxHash(dropped1.txHash)?.status)

        try {
            ledger.transition(dropped1.txHash, BasePaymentStatus.FAILED) { it.copy(feeSpent = true) }
            fail("Expected DROPPED sibling -> FAILED(feeSpent=true) to throw BaseLedgerNonceConflictException")
        } catch (e: BaseLedgerNonceConflictException) {
            assertEquals(BigInteger.ONE, e.nonce)
        }
        assertEquals(BasePaymentStatus.DROPPED, ledger.getByTxHash(dropped1.txHash)?.status)

        val orig2 = ledger.createSubmitting(
            signedRecord(
                nonce = BigInteger.valueOf(2L),
                maxPriorityFeePerGas = BigInteger.valueOf(1_000_000L),
                maxFeePerGas = BigInteger.valueOf(10_000_000L),
                createdAtMs = 15_000L
            )
        )
        ledger.transition(orig2.txHash, BasePaymentStatus.PENDING)
        val repl2 = ledger.createReplacement(
            orig2.txHash,
            signedRecord(
                nonce = BigInteger.valueOf(2L),
                maxPriorityFeePerGas = BigInteger.valueOf(2_000_000L),
                maxFeePerGas = BigInteger.valueOf(20_000_000L),
                createdAtMs = 16_000L
            )
        )
        ledger.transition(orig2.txHash, BasePaymentStatus.FAILED) {
            it.copy(feeSpent = true, statusDetail = BaseWalletEngine.REVERTED_ON_CHAIN_DETAIL)
        }

        try {
            ledger.transition(repl2.txHash, BasePaymentStatus.CONFIRMED)
            fail("Expected open sibling -> CONFIRMED after mined revert to throw BaseLedgerNonceConflictException")
        } catch (e: BaseLedgerNonceConflictException) {
            assertEquals(BigInteger.valueOf(2L), e.nonce)
        }
        try {
            ledger.transition(repl2.txHash, BasePaymentStatus.FAILED) { it.copy(feeSpent = true) }
            fail("Expected open sibling -> FAILED(feeSpent=true) after mined revert to throw BaseLedgerNonceConflictException")
        } catch (e: BaseLedgerNonceConflictException) {
            assertEquals(BigInteger.valueOf(2L), e.nonce)
        }
        assertEquals(BasePaymentStatus.SUBMITTING, ledger.getByTxHash(repl2.txHash)?.status)

        val orig3 = ledger.createSubmitting(signedRecord(nonce = BigInteger.valueOf(3L), createdAtMs = 17_000L))
        ledger.transition(orig3.txHash, BasePaymentStatus.PENDING)
        val cancel3 = ledger.createSubmitting(
            signedRecord(
                toAddr = ADDR_A,
                asset = AssetId.ETH_BASE,
                kind = BaseSendKind.CANCEL,
                amountUnits = BigInteger.ZERO,
                nonce = BigInteger.valueOf(3L),
                gasLimit = BaseConstants.ETH_SEND_MIN_GAS_LIMIT,
                maxPriorityFeePerGas = BigInteger.valueOf(2_000_000L),
                maxFeePerGas = BigInteger.valueOf(20_000_000L),
                createdAtMs = 18_000L,
                cancelOfTxHash = orig3.txHash
            )
        )
        ledger.transition(cancel3.txHash, BasePaymentStatus.PENDING)
        clock = 20_000L
        ledger.recordNoncePassedOrReplaceExternally(
            fromAddress = ADDR_A,
            nonce = BigInteger.valueOf(3L),
            observedAtMs = clock,
            minChecks = 1,
            minGraceMs = 0L
        )
        ledger.transition(cancel3.txHash, BasePaymentStatus.CONFIRMED)

        try {
            ledger.transition(orig3.txHash, BasePaymentStatus.CONFIRMED)
            fail("Expected externally REPLACED sibling -> CONFIRMED to throw BaseLedgerNonceConflictException")
        } catch (e: BaseLedgerNonceConflictException) {
            assertEquals(BigInteger.valueOf(3L), e.nonce)
        }
        try {
            ledger.transition(orig3.txHash, BasePaymentStatus.FAILED) { it.copy(feeSpent = true) }
            fail("Expected externally REPLACED sibling -> FAILED(feeSpent=true) to throw BaseLedgerNonceConflictException")
        } catch (e: BaseLedgerNonceConflictException) {
            assertEquals(BigInteger.valueOf(3L), e.nonce)
        }
        assertEquals(BasePaymentStatus.REPLACED, ledger.getByTxHash(orig3.txHash)?.status)
        db.close()
    }

    @Test
    fun replacedToReplacedRefusesNonExternalRowsNullTargetSelfHashAndUnsealedDetail() {
        val db = openInMemoryDb()
        var clock = 10_000L
        val ledger = BasePaymentLedger(db, nowMs = { clock })
        val otherHash = "0x" + "11".repeat(32)
        val anotherHash = "0x" + "22".repeat(32)

        val nonExternalNull = ledger.createSubmitting(signedRecord(nonce = BigInteger.ZERO, createdAtMs = clock))
        val sealedNull = ledger.transition(nonExternalNull.txHash, BasePaymentStatus.REPLACED)
        try {
            ledger.transition(nonExternalNull.txHash, BasePaymentStatus.REPLACED) {
                it.copy(replacedByTxHash = otherHash, statusDetail = "Replaced by $otherHash")
            }
            fail("Expected REPLACED -> REPLACED on row without EXTERNAL_REPLACEMENT_DETAIL to fail")
        } catch (_: IllegalStateException) {
        }
        assertEquals(sealedNull, ledger.getByTxHash(nonExternalNull.txHash))

        val nonExternalOwned = ledger.createSubmitting(signedRecord(nonce = BigInteger.ONE, createdAtMs = clock))
        val sealedOwned = ledger.transition(nonExternalOwned.txHash, BasePaymentStatus.REPLACED) {
            it.copy(replacedByTxHash = otherHash, statusDetail = "Replaced by $otherHash")
        }
        try {
            ledger.transition(nonExternalOwned.txHash, BasePaymentStatus.REPLACED) {
                it.copy(replacedByTxHash = anotherHash, statusDetail = "Replaced by $anotherHash")
            }
            fail("Expected REPLACED -> REPLACED on already-sealed row to fail")
        } catch (_: IllegalStateException) {
        }
        assertEquals(sealedOwned, ledger.getByTxHash(nonExternalOwned.txHash))

        val extRow = ledger.createSubmitting(signedRecord(nonce = BigInteger.valueOf(2L), createdAtMs = clock))
        ledger.transition(extRow.txHash, BasePaymentStatus.PENDING)
        clock = 20_000L
        ledger.recordNoncePassedOrReplaceExternally(
            fromAddress = ADDR_A,
            nonce = BigInteger.valueOf(2L),
            observedAtMs = clock,
            minChecks = 1,
            minGraceMs = 0L
        )
        val extBefore = ledger.getByTxHash(extRow.txHash)!!
        assertEquals(BaseWalletEngine.EXTERNAL_REPLACEMENT_DETAIL, extBefore.statusDetail)

        try {
            ledger.transition(extRow.txHash, BasePaymentStatus.REPLACED) {
                it.copy(replacedByTxHash = null, statusDetail = "Replaced by unknown")
            }
            fail("Expected REPLACED -> REPLACED with null replacedByTxHash to fail")
        } catch (_: IllegalArgumentException) {
        }
        assertEquals(extBefore, ledger.getByTxHash(extRow.txHash))

        try {
            ledger.transition(extRow.txHash, BasePaymentStatus.REPLACED) {
                it.copy(replacedByTxHash = extRow.txHash, statusDetail = "Replaced by self")
            }
            fail("Expected REPLACED -> REPLACED with self txHash to fail")
        } catch (_: IllegalArgumentException) {
        }
        assertEquals(extBefore, ledger.getByTxHash(extRow.txHash))

        try {
            ledger.transition(extRow.txHash, BasePaymentStatus.REPLACED) {
                it.copy(replacedByTxHash = otherHash)
            }
            fail("Expected REPLACED -> REPLACED leaving EXTERNAL_REPLACEMENT_DETAIL to fail")
        } catch (_: IllegalArgumentException) {
        }
        assertEquals(extBefore, ledger.getByTxHash(extRow.txHash))

        clock = 30_000L
        val sealedExt = ledger.transition(extRow.txHash, BasePaymentStatus.REPLACED) {
            it.copy(replacedByTxHash = otherHash, statusDetail = "Replaced by $otherHash")
        }
        assertEquals(BasePaymentStatus.REPLACED, sealedExt.status)
        assertEquals(otherHash, sealedExt.replacedByTxHash)
        assertEquals("Replaced by $otherHash", sealedExt.statusDetail)
        assertFalse(sealedExt.feeSpent)

        try {
            ledger.transition(extRow.txHash, BasePaymentStatus.REPLACED) {
                it.copy(replacedByTxHash = anotherHash, statusDetail = "Replaced by $anotherHash")
            }
            fail("Expected second REPLACED -> REPLACED after sealing to fail")
        } catch (_: IllegalStateException) {
        }
        try {
            ledger.transition(extRow.txHash, BasePaymentStatus.CONFIRMED)
            fail("Expected REPLACED -> CONFIRMED after sealing to fail")
        } catch (_: IllegalStateException) {
        }
        assertEquals(sealedExt, ledger.getByTxHash(extRow.txHash))
        db.close()
    }

    private fun assertThrowsIllegalArgument(block: () -> Unit) {
        var threw = false
        try {
            block()
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue("Expected IllegalArgumentException", threw)
    }
}
