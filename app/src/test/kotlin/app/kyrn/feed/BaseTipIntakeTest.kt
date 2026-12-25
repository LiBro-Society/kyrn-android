package app.kyrn.feed

import app.kyrn.base.BaseKeyDerivation
import app.kyrn.base.BaseTipReceipt
import app.kyrn.base.BaseTipReceiptPayload
import app.kyrn.base.BaseTipReceiptVerifier
import app.kyrn.base.BaseTipVerificationResult
import app.kyrn.base.Eip55
import app.kyrn.nostr.NostrKeyCrypto
import app.kyrn.nostr.NostrEvent
import app.kyrn.nostr.NostrKind
import app.kyrn.wallet.AssetId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger

private val RETRIES = listOf(30_000L, 120_000L, 600_000L)

private data class Recorded(val eventId: String, val recordAsAlert: Boolean, val account: String)

private fun ev(idByte: String = "11", kind: Int = NostrKind.BASE_TIP_RECEIPT) = NostrEvent(
    id = idByte.repeat(32),
    pubkey = "bb".repeat(32),
    createdAt = 1_750_000_000,
    kind = kind,
    tags = emptyList(),
    content = ""
)

private fun verified(eventId: String = "11".repeat(32)) = BaseTipVerificationResult.Verified(
    eventId = eventId,
    txId = "0x" + "ab".repeat(32),
    postId = "22".repeat(32),
    recipientPubkey = "aa".repeat(32),
    recipientAddress = "0x" + "12".repeat(20),
    asset = AssetId.USDC_BASE,
    amountUnits = BigInteger.valueOf(5_000_000)
)

private class Fake {
    var account: String? = "aa".repeat(32)
    var verifyCalls = 0
    val records = mutableListOf<Recorded>()

    var body: suspend (Int, NostrEvent, (BaseTipVerificationResult.Verified) -> Unit) -> BaseTipVerificationResult =
        { _, ev, onClaimed -> verified(ev.id).also(onClaimed) }

    fun deps(): app.kyrn.feed.BaseTipIntakeDeps = BaseTipIntakeDeps(
        activeAccount = { account },
        verify = { ev, onClaimed ->
            verifyCalls++
            body(verifyCalls, ev, onClaimed)
        },
        record = { ev, _, recordAsAlert, acct ->
            records.add(Recorded(ev.id, recordAsAlert, acct))
        }
    )
}

class BaseTipIntakeTest {
    private val accountA = "aa".repeat(32)
    private val accountC = "cc".repeat(32)

    @Test
    fun verifiedReceiptIsRecordedOnce() = runTest {
        val fake = Fake()
        val intake = BaseTipIntake(scope = this, deps = fake.deps(), retryDelaysMs = RETRIES)

        assertTrue(intake.submit(ev(), recordAsAlert = true))
        advanceUntilIdle()

        assertEquals(1, fake.verifyCalls)
        assertEquals(listOf(Recorded("11".repeat(32), true, accountA)), fake.records)
        assertEquals(0, intake.pendingCountForTests())
    }

    @Test
    fun deferredReceiptIsNotRecordedAndIsRetriedUntilVerified() = runTest {
        val fake = Fake()
        fake.body = { call, ev, onClaimed ->
            if (call == 1) BaseTipVerificationResult.Deferred("Base RPC unreachable")
            else verified(ev.id).also(onClaimed)
        }
        val intake = BaseTipIntake(scope = this, deps = fake.deps(), retryDelaysMs = RETRIES)

        assertTrue(intake.submit(ev(), false))
        runCurrent()
        assertEquals(1, fake.verifyCalls)
        assertTrue(fake.records.isEmpty())

        advanceTimeBy(30_001)
        runCurrent()
        assertEquals(2, fake.verifyCalls)
        assertEquals(1, fake.records.size)
    }

    @Test
    fun retriesStopAfterLastDelay() = runTest {
        val fake = Fake()
        fake.body = { _, _, _ -> BaseTipVerificationResult.Deferred("Base RPC unreachable") }
        val intake = BaseTipIntake(scope = this, deps = fake.deps(), retryDelaysMs = RETRIES)

        assertTrue(intake.submit(ev(), false))
        advanceUntilIdle()

        assertEquals(4, fake.verifyCalls)
        assertTrue(fake.records.isEmpty())
        assertEquals(0, intake.pendingCountForTests())
    }

    @Test
    fun rejectedReceiptIsNeverRetriedOrRecorded() = runTest {
        val fake = Fake()
        fake.body = { _, _, _ -> BaseTipVerificationResult.Rejected("Recipient mismatch") }
        val intake = BaseTipIntake(scope = this, deps = fake.deps(), retryDelaysMs = RETRIES)

        assertTrue(intake.submit(ev(), false))
        advanceUntilIdle()

        assertEquals(1, fake.verifyCalls)
        assertTrue(fake.records.isEmpty())
        assertEquals(0, intake.pendingCountForTests())
    }

    @Test
    fun walletWipedDeferralIsNotRetried() = runTest {
        val fake = Fake()
        fake.body = { _, _, _ ->
            BaseTipVerificationResult.Deferred(BaseTipReceiptVerifier.WALLET_WIPED_REASON)
        }
        val intake = BaseTipIntake(scope = this, deps = fake.deps(), retryDelaysMs = RETRIES)

        assertTrue(intake.submit(ev(), false))
        advanceUntilIdle()

        assertEquals(1, fake.verifyCalls)
        assertTrue(fake.records.isEmpty())
    }

    @Test
    fun verifierExceptionIsRetried() = runTest {
        val fake = Fake()
        fake.body = { call, ev, onClaimed ->
            if (call == 1) throw RuntimeException("network gone")
            else verified(ev.id).also(onClaimed)
        }
        val intake = BaseTipIntake(scope = this, deps = fake.deps(), retryDelaysMs = RETRIES)

        assertTrue(intake.submit(ev(), false))
        advanceUntilIdle()

        assertEquals(2, fake.verifyCalls)
        assertEquals(1, fake.records.size)
    }

    @Test
    fun duplicateWhileInFlightJoinsTheRunningCheck() = runTest {
        val fake = Fake()
        val gate = CompletableDeferred<Unit>()
        fake.body = { _, ev, onClaimed ->
            gate.await()
            verified(ev.id).also(onClaimed)
        }
        val intake = BaseTipIntake(scope = this, deps = fake.deps(), retryDelaysMs = RETRIES)

        assertTrue(intake.submit(ev(), false))
        assertTrue(intake.submit(ev(), false))
        assertTrue(intake.submit(ev(), true))
        runCurrent()
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(1, fake.verifyCalls)
        assertEquals(listOf(Recorded("11".repeat(32), true, accountA)), fake.records)
    }

    @Test
    fun alertAskedAfterClaimRunsOneMorePass() = runTest {
        val fake = Fake()
        val gate = CompletableDeferred<Unit>()
        fake.body = { call, ev, onClaimed ->
            if (call == 1) {
                onClaimed(verified(ev.id))
                gate.await()
                verified(ev.id)
            } else {
                verified(ev.id).also(onClaimed)
            }
        }
        val intake = BaseTipIntake(scope = this, deps = fake.deps(), retryDelaysMs = RETRIES)

        assertTrue(intake.submit(ev(), false))
        runCurrent()
        assertEquals(1, fake.records.size)

        assertTrue(intake.submit(ev(), true))
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(2, fake.verifyCalls)
        assertEquals(listOf(false, true), fake.records.map { it.recordAsAlert })
    }

    @Test
    fun accountChangeBeforeClaimRecordsNothing() = runTest {
        val fake = Fake()
        fake.body = { _, ev, onClaimed ->
            fake.account = accountC
            verified(ev.id).also(onClaimed)
        }
        val intake = BaseTipIntake(scope = this, deps = fake.deps(), retryDelaysMs = RETRIES)

        assertTrue(intake.submit(ev(), false))
        advanceUntilIdle()

        assertTrue(fake.records.isEmpty())
    }

    @Test
    fun clearDropsPendingChecks() = runTest {
        val fake = Fake()
        fake.body = { _, _, _ -> BaseTipVerificationResult.Deferred("Base RPC unreachable") }
        val intake = BaseTipIntake(scope = this, deps = fake.deps(), retryDelaysMs = RETRIES)

        assertTrue(intake.submit(ev(), false))
        runCurrent()
        assertEquals(1, fake.verifyCalls)

        intake.clear()
        advanceUntilIdle()

        assertEquals(1, fake.verifyCalls)
        assertEquals(0, intake.pendingCountForTests())
        assertTrue(fake.records.isEmpty())
    }

    @Test
    fun submitRefusesWrongKindBadIdOrNoAccount() = runTest {
        val fake = Fake()
        val intake = BaseTipIntake(scope = this, deps = fake.deps(), retryDelaysMs = RETRIES)

        assertFalse(intake.submit(ev(kind = NostrKind.KASPA_TIP_RECEIPT), false))
        assertFalse(intake.submit(ev("zz"), false))
        assertFalse(intake.submit(ev().copy(id = "a".repeat(10)), false))
        fake.account = null
        assertFalse(intake.submit(ev(), false))
        advanceUntilIdle()

        assertEquals(0, fake.verifyCalls)
        assertTrue(fake.records.isEmpty())
    }

    @Test
    fun pendingCapRefusesNewIds() = runTest {
        val fake = Fake()
        val gate = CompletableDeferred<Unit>()
        fake.body = { _, ev, onClaimed ->
            gate.await()
            verified(ev.id).also(onClaimed)
        }
        val intake = BaseTipIntake(
            scope = this,
            deps = fake.deps(),
            retryDelaysMs = RETRIES,
            maxPending = 1
        )

        assertTrue(intake.submit(ev("11"), false))
        assertFalse(intake.submit(ev("22"), false))
        assertTrue(intake.submit(ev("11"), false))
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(1, fake.verifyCalls)
    }

    @Test
    fun differentEventIdsAreCheckedSeparately() = runTest {
        val fake = Fake()
        val intake = BaseTipIntake(scope = this, deps = fake.deps(), retryDelaysMs = RETRIES)

        assertTrue(intake.submit(ev("11"), false))
        assertTrue(intake.submit(ev("22"), false))
        advanceUntilIdle()

        assertEquals(2, fake.verifyCalls)
        assertEquals(2, fake.records.size)
        assertEquals(
            setOf("11".repeat(32), "22".repeat(32)),
            fake.records.map { it.eventId }.toSet()
        )
    }

    private fun signedTipEvent(
        recipientPubkey: String = "aa".repeat(32),
        senderKeyPair: Pair<String, String> = NostrKeyCrypto.generateKeyPair(),
        amountUnits: BigInteger = BigInteger.valueOf(5_000_000),
        baseAddressOverride: String? = null,
        createdAt: Int = (System.currentTimeMillis() / 1000L).toInt()
    ): NostrEvent {
        val basePriv = ByteArray(32) { 0x44 }
        val baseAddr = baseAddressOverride ?: BaseKeyDerivation.addressFromPrivateKey(basePriv)
        return BaseTipReceipt.buildEvent(
            recipientPubkey = recipientPubkey,
            postId = "22".repeat(32),
            asset = AssetId.USDC_BASE,
            txId = "0x" + "ab".repeat(32),
            baseAddress = baseAddr,
            amountUnits = amountUnits,
            senderNostrPubkeyHex = senderKeyPair.second,
            senderNostrPrivateKeyHex = senderKeyPair.first,
            basePrivateKey = basePriv,
            createdAt = createdAt
        )
    }

    @Test
    fun pendingTipNoticeEmitsOnceForValidAlertReceiptAndRejectsInvalidOrSelf() = runTest {
        val fake = Fake()
        val (acctPriv, acctPub) = NostrKeyCrypto.generateKeyPair()
        fake.account = acctPub
        val ownBaseAddr = BaseKeyDerivation.addressFromPrivateKey(ByteArray(32) { 0x44 })
        val otherBaseAddr = BaseKeyDerivation.addressFromPrivateKey(ByteArray(32) { 0x55 })
        var wiping = false
        val nowSec = System.currentTimeMillis() / 1000L
        val pendingCalls = mutableListOf<Triple<String, BaseTipReceiptPayload, String>>()
        val intake = BaseTipIntake(
            scope = this,
            deps = BaseTipIntakeDeps(
                activeAccount = { fake.account },
                verify = { ev, onClaimed ->
                    fake.verifyCalls++
                    verified(ev.id).also(onClaimed)
                },
                record = { ev, _, recordAsAlert, account ->
                    fake.records.add(Recorded(ev.id, recordAsAlert, account))
                },
                onPendingTip = { ev, payload, account ->
                    pendingCalls.add(Triple(ev.id, payload, account))
                },
                isWiping = { wiping },
                ownBaseAddress = { ownBaseAddr },
                nowSec = { nowSec }
            ),
            retryDelaysMs = RETRIES
        )

        val valid = signedTipEvent(recipientPubkey = acctPub, baseAddressOverride = ownBaseAddr, createdAt = nowSec.toInt())
        assertTrue(intake.submit(valid, recordAsAlert = true))
        assertTrue(intake.submit(valid, recordAsAlert = true))
        assertEquals(1, pendingCalls.size)

        val nonAlert = signedTipEvent(recipientPubkey = acctPub, amountUnits = BigInteger.valueOf(6_000_000), baseAddressOverride = ownBaseAddr, createdAt = nowSec.toInt())
        assertTrue(intake.submit(nonAlert, recordAsAlert = false))
        assertEquals(1, pendingCalls.size)

        val selfTip = signedTipEvent(recipientPubkey = acctPub, senderKeyPair = acctPriv to acctPub, baseAddressOverride = ownBaseAddr, createdAt = nowSec.toInt())
        assertTrue(intake.submit(selfTip, recordAsAlert = true))
        assertEquals(1, pendingCalls.size)

        val wrongRecipient = signedTipEvent(recipientPubkey = "cc".repeat(32), baseAddressOverride = ownBaseAddr, createdAt = nowSec.toInt())
        assertTrue(intake.submit(wrongRecipient, recordAsAlert = true))
        assertEquals(1, pendingCalls.size)

        val wrongBaseAddr = signedTipEvent(recipientPubkey = acctPub, baseAddressOverride = otherBaseAddr, createdAt = nowSec.toInt())
        assertTrue(intake.submit(wrongBaseAddr, recordAsAlert = true))
        assertEquals(1, pendingCalls.size)

        val zeroBaseAddr = valid.copy(
            id = "88".repeat(32),
            tags = valid.tags.map { if (it.firstOrNull() == "base_addr") listOf("base_addr", "0x" + "00".repeat(20)) else it }
        )
        assertTrue(intake.submit(zeroBaseAddr, recordAsAlert = true))
        assertEquals(1, pendingCalls.size)

        val staleTip = signedTipEvent(
            recipientPubkey = acctPub,
            baseAddressOverride = ownBaseAddr,
            createdAt = (nowSec - BaseTipIntake.PENDING_NOTICE_MAX_AGE_SEC - 60L).toInt()
        )
        assertTrue(intake.submit(staleTip, recordAsAlert = true))
        assertEquals(1, pendingCalls.size)

        val futureTip = signedTipEvent(
            recipientPubkey = acctPub,
            baseAddressOverride = ownBaseAddr,
            createdAt = (nowSec + BaseTipIntake.PENDING_NOTICE_MAX_FUTURE_SEC + 60L).toInt()
        )
        assertTrue(intake.submit(futureTip, recordAsAlert = true))
        assertEquals(1, pendingCalls.size)

        val badSig = valid.copy(
            id = "99".repeat(32),
            tags = valid.tags.map { if (it.firstOrNull() == "evm_sig") listOf("evm_sig", "0x" + "00".repeat(65)) else it }
        )
        assertTrue(intake.submit(badSig, recordAsAlert = true))
        assertEquals(1, pendingCalls.size)

        wiping = true
        val duringWipe = signedTipEvent(recipientPubkey = acctPub, amountUnits = BigInteger.valueOf(7_000_000), baseAddressOverride = ownBaseAddr, createdAt = nowSec.toInt())
        assertFalse(intake.submit(duringWipe, recordAsAlert = true))
        assertEquals(1, pendingCalls.size)

        advanceUntilIdle()
    }

    @Test
    fun pendingTipNoticeRejectsSeededMalformedEventsCleanly() = runTest {
        val fake = Fake()
        val (_, acctPub) = NostrKeyCrypto.generateKeyPair()
        fake.account = acctPub
        val ownBaseAddr = BaseKeyDerivation.addressFromPrivateKey(ByteArray(32) { 0x44 })
        val nowSec = System.currentTimeMillis() / 1000L
        val pendingCalls = mutableListOf<String>()
        val intake = BaseTipIntake(
            scope = this,
            deps = BaseTipIntakeDeps(
                activeAccount = { fake.account },
                verify = { _, _ -> BaseTipVerificationResult.Rejected("bad") },
                record = { _, _, _, _ -> },
                onPendingTip = { ev, _, _ -> pendingCalls.add(ev.id) },
                isWiping = { false },
                ownBaseAddress = { ownBaseAddr },
                nowSec = { nowSec }
            ),
            retryDelaysMs = RETRIES
        )
        val rng = java.util.Random(0x5C_9737_001L)
        val hexChars = "0123456789abcdef"
        fun randHex(n: Int) = buildString(n) { repeat(n) { append(hexChars[rng.nextInt(16)]) } }
        val baseEv = signedTipEvent(recipientPubkey = acctPub, baseAddressOverride = ownBaseAddr, createdAt = nowSec.toInt())
        repeat(200) { i ->
            val mutated = when (i % 5) {
                0 -> baseEv.copy(id = randHex(64), sig = randHex(128))
                1 -> baseEv.copy(id = randHex(64), tags = baseEv.tags.shuffled(rng).drop(1))
                2 -> baseEv.copy(id = randHex(64), tags = listOf(listOf("p", acctPub), listOf("base_addr", "0x" + randHex(rng.nextInt(45)))))
                3 -> baseEv.copy(id = randHex(64), createdAt = rng.nextInt())
                else -> baseEv.copy(id = randHex(rng.nextInt(70)), content = "x".repeat(rng.nextInt(64)))
            }
            intake.submit(mutated, recordAsAlert = true)
        }
        assertEquals(0, pendingCalls.size)
        advanceUntilIdle()
    }
}
