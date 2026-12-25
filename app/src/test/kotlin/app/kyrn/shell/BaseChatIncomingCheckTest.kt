package app.kyrn.shell

import app.kyrn.base.BaseChatPaymentCheckResult
import app.kyrn.base.BaseChatPaymentTagPayload
import app.kyrn.wallet.AssetId
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger

class BaseChatIncomingCheckTest {
    private companion object {
        const val ADDR_A = "0x1dD9058722aBEE7Eb7c24B7270c5F88D342E2e90"
        const val RECIPIENT = "0xd8dA6BF26964aF9D7eEd9e03E53415D37aA96045"
        const val OTHER_ADDR = "0x5aAeb6053F3E94C9b9A09f33669435E7Ef1BeAed"
        val SIG: String = "0x" + "11".repeat(64) + "1b"
        const val MESSAGE_ID = "msg-1"
        const val CLAIMED_UNITS = 5_000_000L
        val OWNER: String = "cd".repeat(32)
        val OTHER_OWNER: String = "ef".repeat(32)
        val PEER: String = "ab".repeat(32)
    }

    private fun hashOf(n: Int): String = "0x" + n.toString(16).padStart(64, '0')

    private fun payload(
        txId: String = hashOf(1),
        asset: AssetId = AssetId.USDC_BASE,
        units: Long = CLAIMED_UNITS
    ): BaseChatPaymentTagPayload = BaseChatPaymentTagPayload(
        txId = txId,
        asset = asset,
        amountUnits = BigInteger.valueOf(units),
        baseAddress = RECIPIENT,
        evmFrom = ADDR_A,
        evmSig = SIG
    )

    private fun entry(
        txHash: String = hashOf(1),
        owner: String = OWNER,
        outgoing: Boolean = false,
        verified: Boolean = false,
        refuted: Boolean = false,
        messageId: String? = MESSAGE_ID,
        evmFrom: String? = ADDR_A,
        evmSig: String? = SIG
    ): BaseChatPaymentEntry = BaseChatPaymentEntry(
        txHash = txHash,
        peerPubkey = PEER,
        outgoing = outgoing,
        asset = "usdc_base",
        amountUnits = CLAIMED_UNITS.toString(),
        address = RECIPIENT,
        timestampMs = 1L,
        ownerPubkey = owner,
        verified = verified,
        refuted = refuted,
        messageId = messageId,
        evmFrom = evmFrom,
        evmSig = evmSig
    )

    private class Harness {
        var account: String? = OWNER
        var ownAddress: String? = RECIPIENT
        var wiping = false
        var result: BaseChatPaymentCheckResult = BaseChatPaymentCheckResult.NotFound
        var throwOnVerify = false
        var onVerify: () -> Unit = {}

        var verifyCalls = 0
        var seenPayload: BaseChatPaymentTagPayload? = null
        var seenSender: String? = null
        var seenOwner: String? = null
        var seenAddress: String? = null
        var seenMessageId: String? = null
        var seenStillCurrent: (() -> Boolean)? = null

        val deps = BaseIncomingCheckDeps(
            activeAccount = { account },
            ownBaseAddress = { ownAddress },
            isWiping = { wiping },
            verify = { payload, sender, owner, address, messageId, stillCurrent ->
                verifyCalls++
                seenPayload = payload
                seenSender = sender
                seenOwner = owner
                seenAddress = address
                seenMessageId = messageId
                seenStillCurrent = stillCurrent
                onVerify()
                if (throwOnVerify) throw IllegalStateException("verifier failed")
                result
            }
        )
    }

    private suspend fun check(h: Harness, e: BaseChatPaymentEntry, owner: String = OWNER): BaseIncomingCheckWrite =
        BaseChatIncomingCheck.checkOnce(e, owner, h.deps)

    @Test
    fun verifiedWithSameAssetAndEqualUnitsIsVerified() = runTest {
        val h = Harness()
        h.result = BaseChatPaymentCheckResult.Verified(AssetId.USDC_BASE, BigInteger.valueOf(CLAIMED_UNITS))
        assertEquals(BaseIncomingCheckWrite.VERIFIED, check(h, entry()))
        assertEquals(1, h.verifyCalls)
    }

    @Test
    fun verifiedWithMoreUnitsThanClaimedIsVerified() = runTest {
        val h = Harness()
        h.result = BaseChatPaymentCheckResult.Verified(AssetId.USDC_BASE, BigInteger.valueOf(CLAIMED_UNITS + 1))
        assertEquals(BaseIncomingCheckWrite.VERIFIED, check(h, entry()))
    }

    @Test
    fun verifiedWithFewerUnitsIsRefuted() = runTest {
        val h = Harness()
        h.result = BaseChatPaymentCheckResult.Verified(AssetId.USDC_BASE, BigInteger.valueOf(CLAIMED_UNITS - 1))
        assertEquals(BaseIncomingCheckWrite.REFUTED, check(h, entry()))
    }

    @Test
    fun verifiedWithOtherAssetIsRefuted() = runTest {
        val h = Harness()
        h.result = BaseChatPaymentCheckResult.Verified(AssetId.ETH_BASE, BigInteger.valueOf(CLAIMED_UNITS))
        assertEquals(BaseIncomingCheckWrite.REFUTED, check(h, entry()))
    }

    @Test
    fun refutedResultIsRefuted() = runTest {
        val h = Harness()
        h.result = BaseChatPaymentCheckResult.Refuted("wrong recipient")
        assertEquals(BaseIncomingCheckWrite.REFUTED, check(h, entry()))
    }

    @Test
    fun notFoundResultIsNothing() = runTest {
        val h = Harness()
        h.result = BaseChatPaymentCheckResult.NotFound
        assertEquals(BaseIncomingCheckWrite.NOTHING, check(h, entry()))
    }

    @Test
    fun unresolvedResultIsNothing() = runTest {
        val h = Harness()
        h.result = BaseChatPaymentCheckResult.Unresolved("rpc unavailable")
        assertEquals(BaseIncomingCheckWrite.NOTHING, check(h, entry()))
    }

    @Test
    fun verifyThrowingIsNothing() = runTest {
        val h = Harness()
        h.throwOnVerify = true
        assertEquals(BaseIncomingCheckWrite.NOTHING, check(h, entry()))
        assertEquals(1, h.verifyCalls)
    }

    @Test
    fun accountSwitchDuringVerifyIsNothingAndStillCurrentIsFalse() = runTest {
        val h = Harness()
        h.result = BaseChatPaymentCheckResult.Verified(AssetId.USDC_BASE, BigInteger.valueOf(CLAIMED_UNITS))
        h.onVerify = { h.account = OTHER_OWNER }
        assertEquals(BaseIncomingCheckWrite.NOTHING, check(h, entry()))
        val stillCurrent = h.seenStillCurrent ?: error("verify did not receive accountStillCurrent")
        assertFalse(stillCurrent())
    }

    @Test
    fun ownBaseAddressChangeDuringVerifyIsNothing() = runTest {
        val h = Harness()
        h.result = BaseChatPaymentCheckResult.Verified(AssetId.USDC_BASE, BigInteger.valueOf(CLAIMED_UNITS))
        h.onVerify = { h.ownAddress = OTHER_ADDR }
        assertEquals(BaseIncomingCheckWrite.NOTHING, check(h, entry()))
    }

    @Test
    fun wipingAtStartIsNothingAndVerifyNotCalled() = runTest {
        val h = Harness()
        h.wiping = true
        h.result = BaseChatPaymentCheckResult.Verified(AssetId.USDC_BASE, BigInteger.valueOf(CLAIMED_UNITS))
        assertEquals(BaseIncomingCheckWrite.NOTHING, check(h, entry()))
        assertEquals(0, h.verifyCalls)
    }

    @Test
    fun wipingStartsDuringVerifyIsNothing() = runTest {
        val h = Harness()
        h.result = BaseChatPaymentCheckResult.Verified(AssetId.USDC_BASE, BigInteger.valueOf(CLAIMED_UNITS))
        h.onVerify = { h.wiping = true }
        assertEquals(BaseIncomingCheckWrite.NOTHING, check(h, entry()))
        assertEquals(1, h.verifyCalls)
    }

    @Test
    fun activeAccountDifferentFromOwnerAtStartIsNothingAndVerifyNotCalled() = runTest {
        val h = Harness()
        h.account = OTHER_OWNER
        h.result = BaseChatPaymentCheckResult.Verified(AssetId.USDC_BASE, BigInteger.valueOf(CLAIMED_UNITS))
        assertEquals(BaseIncomingCheckWrite.NOTHING, check(h, entry()))
        assertEquals(0, h.verifyCalls)
    }

    @Test
    fun alreadyVerifiedEntryIsNothingAndVerifyNotCalled() = runTest {
        val h = Harness()
        assertEquals(BaseIncomingCheckWrite.NOTHING, check(h, entry(verified = true)))
        assertEquals(0, h.verifyCalls)
    }

    @Test
    fun refutedEntryIsNothingAndVerifyNotCalled() = runTest {
        val h = Harness()
        assertEquals(BaseIncomingCheckWrite.NOTHING, check(h, entry(refuted = true)))
        assertEquals(0, h.verifyCalls)
    }

    @Test
    fun outgoingEntryIsNothingAndVerifyNotCalled() = runTest {
        val h = Harness()
        assertEquals(BaseIncomingCheckWrite.NOTHING, check(h, entry(outgoing = true)))
        assertEquals(0, h.verifyCalls)
    }

    @Test
    fun entryOfAnotherOwnerIsNothingAndVerifyNotCalled() = runTest {
        val h = Harness()
        assertEquals(BaseIncomingCheckWrite.NOTHING, check(h, entry(owner = OTHER_OWNER)))
        assertEquals(0, h.verifyCalls)
    }

    @Test
    fun entryWithNullMessageIdIsNothingAndVerifyNotCalled() = runTest {
        val h = Harness()
        assertEquals(BaseIncomingCheckWrite.NOTHING, check(h, entry(messageId = null)))
        assertEquals(0, h.verifyCalls)
    }

    @Test
    fun entryWithNullEvmFromIsNothingAndVerifyNotCalled() = runTest {
        val h = Harness()
        assertEquals(BaseIncomingCheckWrite.NOTHING, check(h, entry(evmFrom = null)))
        assertEquals(0, h.verifyCalls)
    }

    @Test
    fun verifyReceivesCapturedAddressOwnerPeerAndMessageId() = runTest {
        val h = Harness()
        h.result = BaseChatPaymentCheckResult.NotFound
        val e = entry()
        check(h, e)
        assertEquals(1, h.verifyCalls)
        assertEquals(RECIPIENT, h.seenAddress)
        assertEquals(OWNER, h.seenOwner)
        assertEquals(e.peerPubkey, h.seenSender)
        assertEquals(MESSAGE_ID, h.seenMessageId)
        assertEquals(e.txHash, h.seenPayload?.txId)
        assertTrue(h.seenStillCurrent != null)
    }

    @Test
    fun isRpcUnreachableReasonMatchesBaseRpcErrorsOnly() {
        assertTrue(BaseChatIncomingCheck.isRpcUnreachableReason("Base RPC unreachable: timeout"))
        assertTrue(BaseChatIncomingCheck.isRpcUnreachableReason("Network error fetching receipt: timeout"))
        assertFalse(BaseChatIncomingCheck.isRpcUnreachableReason("Own Base address unavailable"))
        assertFalse(BaseChatIncomingCheck.isRpcUnreachableReason("Verification rate limit reached"))
    }

    @Test
    fun cancellationIsRethrownAndAccountChangeClearsUnreachable() = runTest {
        val h = Harness()
        val deps = BaseIncomingCheckDeps(
            activeAccount = { OWNER },
            ownBaseAddress = { RECIPIENT },
            isWiping = { false },
            verify = { _, _, _, _, _, _ -> throw kotlinx.coroutines.CancellationException("cancelled") }
        )
        var threw = false
        try {
            BaseChatIncomingCheck.checkOnce(entry(), OWNER, deps)
        } catch (_: kotlinx.coroutines.CancellationException) {
            threw = true
        }
        assertTrue(threw)
        BaseChatIncomingCheck.clearForAccountChange()
        assertFalse(BaseChatIncomingCheck.rpcUnreachable.value)
    }
}
