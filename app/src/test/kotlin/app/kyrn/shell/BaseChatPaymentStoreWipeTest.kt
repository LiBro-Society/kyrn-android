package app.kyrn.shell

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import app.kyrn.base.BaseChatPaymentTagPayload
import app.kyrn.base.BasePaymentRecord
import app.kyrn.base.BasePaymentStatus
import app.kyrn.base.BaseSendKind
import app.kyrn.services.KyrnPrefs
import app.kyrn.wallet.AssetId
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.math.BigInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BaseChatPaymentStoreWipeTest {
    private companion object {
        const val ADDR_A = "0x1dD9058722aBEE7Eb7c24B7270c5F88D342E2e90"
        const val RECIPIENT = "0xd8dA6BF26964aF9D7eEd9e03E53415D37aA96045"
        const val RAW_TX = "0x02f86b"
        const val NOW_MS = 2_000_000L
        val OWNER: String = "cd".repeat(32)
        val OTHER_OWNER: String = "ef".repeat(32)
        val PEER: String = "ab".repeat(32)
        val GAS_LIMIT_USDC: BigInteger = BigInteger.valueOf(72_000L)
        val GAS_LIMIT_ETH: BigInteger = BigInteger.valueOf(21_000L)
        val MAX_FEE_GAS: BigInteger = BigInteger.valueOf(11_000_000L)
        val PRIORITY_GAS: BigInteger = BigInteger.valueOf(1_000_000L)
        val L1_CEILING: BigInteger = BigInteger.valueOf(1_000_000_000_000L)
    }

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        app.kyrn.feed.FeedAccount.resetForTests()
        BaseChatPaymentStore.resetForTests()
        ChatPaymentStore.clear(context)
    }

    @After
    fun tearDown() {
        ChatPaymentStore.clear(context)
        BaseChatPaymentStore.resetForTests()
        app.kyrn.feed.FeedAccount.resetForTests()
    }

    private fun hashOf(n: Int): String = "0x" + n.toString(16).padStart(64, '0')

    private fun record(
        txHash: String = hashOf(170),
        asset: AssetId = AssetId.USDC_BASE,
        amountUnits: BigInteger = BigInteger.valueOf(5_000_000L),
        createdAtMs: Long = NOW_MS - 120_000L
    ): BasePaymentRecord {
        val gasLimit = if (asset == AssetId.ETH_BASE) GAS_LIMIT_ETH else GAS_LIMIT_USDC
        val maxFeeWei = gasLimit.multiply(MAX_FEE_GAS).add(L1_CEILING)
        return BasePaymentRecord(
            txHash = txHash,
            asset = asset,
            kind = BaseSendKind.CHAT_PAY,
            nonce = BigInteger.ZERO,
            rawTxHex = RAW_TX,
            fromAddr = ADDR_A,
            toAddr = RECIPIENT,
            amountUnits = amountUnits,
            gasLimit = gasLimit,
            maxFeePerGas = MAX_FEE_GAS,
            maxPriorityFeePerGas = PRIORITY_GAS,
            l1FeeCeilingWei = L1_CEILING,
            maxFeeWei = maxFeeWei,
            status = BasePaymentStatus.PENDING,
            createdAtMs = createdAtMs,
            everBroadcast = true
        )
    }

    private fun storedJson(): String? = KyrnPrefs.chatPayments(context).getString("base_entries", null)

    @Test
    fun currentGenerationStoresTheSentEntry() {
        val generation = BaseChatPaymentStore.writeGeneration()
        assertTrue(BaseChatPaymentStore.recordOutgoingBase(context, PEER, record(), OWNER, generation))
        assertEquals(1, BaseChatPaymentStore.entries.value.size)
        assertTrue(storedJson().orEmpty().contains(hashOf(170)))
    }

    @Test
    fun wipeBetweenSendAndOutcomeLeavesFileEmpty() {
        val generation = BaseChatPaymentStore.writeGeneration()
        ChatPaymentStore.clear(context)
        assertFalse(BaseChatPaymentStore.recordOutgoingBase(context, PEER, record(), OWNER, generation))
        assertTrue(BaseChatPaymentStore.entries.value.isEmpty())
        assertTrue(KyrnPrefs.chatPayments(context).all.isEmpty())
    }

    @Test
    fun accountReplacementBetweenSendAndOutcomeStoresNothing() {
        val generation = BaseChatPaymentStore.writeGeneration()
        BaseChatPaymentStore.clearOtherOwners(context, OTHER_OWNER)
        assertFalse(BaseChatPaymentStore.recordOutgoingBase(context, PEER, record(), OWNER, generation))
        assertTrue(BaseChatPaymentStore.entries.value.isEmpty())
        assertFalse(storedJson().orEmpty().contains(hashOf(170)))
    }

    @Test
    fun aNewSendAfterTheWipeStoresAgain() {
        ChatPaymentStore.clear(context)
        val generation = BaseChatPaymentStore.writeGeneration()
        assertTrue(BaseChatPaymentStore.recordOutgoingBase(context, PEER, record(), OWNER, generation))
        assertEquals(1, BaseChatPaymentStore.entries.value.size)
    }

    @Test
    fun wipeBeforeIncomingCheckOrNoticeMarkLeavesFileEmpty() {
        val genBefore = BaseChatPaymentStore.writeGeneration()
        val payload = BaseChatPaymentTagPayload(
            txId = hashOf(171),
            asset = AssetId.USDC_BASE,
            amountUnits = BigInteger.valueOf(5_000_000L),
            baseAddress = RECIPIENT,
            evmFrom = ADDR_A,
            evmSig = "0x" + "11".repeat(65),
            isTipNotice = false
        )
        ChatPaymentStore.clear(context)
        assertFalse(
            BaseChatPaymentStore.recordIncomingBase(
                context, OWNER, PEER, payload, "msg-1", NOW_MS,
                fromStranger = false, expectedGeneration = genBefore
            )
        )
        BaseChatPaymentStore.markIncomingChecked(context, OWNER, hashOf(171), PEER, verified = true, expectedGeneration = genBefore)
        BaseChatPaymentStore.markNoticeSent(context, hashOf(170), OWNER, expectedGeneration = genBefore)
        assertTrue(BaseChatPaymentStore.entries.value.isEmpty())
        assertTrue(KyrnPrefs.chatPayments(context).all.isEmpty())
    }

    @Test
    fun clearOtherOwnersWhileUnloadedIsQueuedAndDropsPriorOwnerOnLoad() {
        assertTrue(BaseChatPaymentStore.recordOutgoingBase(context, PEER, record(), OWNER, BaseChatPaymentStore.writeGeneration()))
        assertTrue(storedJson().orEmpty().contains(hashOf(170)))
        BaseChatPaymentStore.resetForTests()

        val failingContext = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
                throw IllegalStateException("prefs unavailable during migration")
            }
        }
        BaseChatPaymentStore.clearOtherOwners(failingContext, OTHER_OWNER)

        val payload = BaseChatPaymentTagPayload(
            txId = hashOf(172),
            asset = AssetId.USDC_BASE,
            amountUnits = BigInteger.valueOf(5_000_000L),
            baseAddress = RECIPIENT,
            evmFrom = ADDR_A,
            evmSig = "0x" + "11".repeat(65),
            isTipNotice = false
        )
        assertFalse(
            BaseChatPaymentStore.recordIncomingBase(
                failingContext, OTHER_OWNER, PEER, payload, "msg-unloaded", NOW_MS, fromStranger = false
            )
        )

        BaseChatPaymentStore.load(context)
        assertFalse(BaseChatPaymentStore.entries.value.any { it.safeOwner() == OWNER })
        assertFalse(storedJson().orEmpty().contains(hashOf(170)))
        assertTrue(BaseChatPaymentStore.entries.value.any { it.txHash == hashOf(172) && it.safeOwner() == OTHER_OWNER })
    }
}
