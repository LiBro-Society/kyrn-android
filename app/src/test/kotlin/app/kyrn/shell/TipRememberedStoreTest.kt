package app.kyrn.shell

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.kyrn.feed.FeedNetwork
import app.kyrn.kaspa.KaspaPreferenceManager
import app.kyrn.wallet.AssetAmount
import app.kyrn.wallet.AssetId
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.math.BigInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TipRememberedStoreTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        KaspaPreferenceManager.wipe(context)
        KaspaPreferenceManager.init(context)
    }

    @After
    fun tearDown() {
        KaspaPreferenceManager.wipe(context)
    }

    @Test
    fun savesAndReloadsPerAssetRememberedAmountsAndLastAsset() {
        assertNull(KaspaPreferenceManager.lastTipAssetFlow.value)
        assertEquals(0L, KaspaPreferenceManager.defaultAmountFlow.value)
        assertNull(KaspaPreferenceManager.rememberedAmountFor(AssetId.KAS))
        assertNull(KaspaPreferenceManager.rememberedAmountFor(AssetId.USDC_BASE))
        assertNull(KaspaPreferenceManager.rememberedAmountFor(AssetId.ETH_BASE))

        val kasTip = AssetAmount(AssetId.KAS, BigInteger.valueOf(3_000_000_000L))
        KaspaPreferenceManager.saveRememberedTip(context, kasTip)
        assertEquals(AssetId.KAS, KaspaPreferenceManager.lastTipAssetFlow.value)
        assertEquals(3_000_000_000L, KaspaPreferenceManager.defaultAmountFlow.value)
        assertEquals(kasTip, KaspaPreferenceManager.rememberedAmountFor(AssetId.KAS))

        val usdcTip = AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(2_000_000L))
        KaspaPreferenceManager.saveRememberedTip(context, usdcTip)
        assertEquals(AssetId.USDC_BASE, KaspaPreferenceManager.lastTipAssetFlow.value)
        assertEquals(kasTip, KaspaPreferenceManager.rememberedAmountFor(AssetId.KAS))
        assertEquals(usdcTip, KaspaPreferenceManager.rememberedAmountFor(AssetId.USDC_BASE))

        val ethTip = AssetAmount(AssetId.ETH_BASE, BigInteger("20000000000000000000"))
        KaspaPreferenceManager.saveRememberedTip(context, ethTip)
        assertEquals(AssetId.ETH_BASE, KaspaPreferenceManager.lastTipAssetFlow.value)
        assertEquals(ethTip, KaspaPreferenceManager.rememberedAmountFor(AssetId.ETH_BASE))

        KaspaPreferenceManager.init(context)
        assertEquals(AssetId.ETH_BASE, KaspaPreferenceManager.lastTipAssetFlow.value)
        assertEquals(kasTip, KaspaPreferenceManager.rememberedAmountFor(AssetId.KAS))
        assertEquals(usdcTip, KaspaPreferenceManager.rememberedAmountFor(AssetId.USDC_BASE))
        assertEquals(ethTip, KaspaPreferenceManager.rememberedAmountFor(AssetId.ETH_BASE))
    }

    @Test
    fun ignoresZeroAmountsCorruptPrefsAndClearsOnWipe() {
        KaspaPreferenceManager.saveRememberedTip(context, AssetAmount.zero(AssetId.USDC_BASE))
        assertNull(KaspaPreferenceManager.lastTipAssetFlow.value)
        assertNull(KaspaPreferenceManager.rememberedAmountFor(AssetId.USDC_BASE))

        context.getSharedPreferences("kaspa_settings", Context.MODE_PRIVATE).edit()
            .putString("last_tip_asset", "invalid_asset")
            .putString("default_amount_usdc_units", "-10")
            .putString("default_amount_eth_wei", "not_digits")
            .commit()
        KaspaPreferenceManager.init(context)
        assertNull(KaspaPreferenceManager.lastTipAssetFlow.value)
        assertNull(KaspaPreferenceManager.defaultUsdcAmountFlow.value)
        assertNull(KaspaPreferenceManager.defaultEthAmountFlow.value)

        KaspaPreferenceManager.saveRememberedTip(
            context,
            AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(5_000_000L))
        )
        KaspaPreferenceManager.wipe(context)
        assertNull(KaspaPreferenceManager.lastTipAssetFlow.value)
        assertNull(KaspaPreferenceManager.defaultUsdcAmountFlow.value)
        assertNull(KaspaPreferenceManager.defaultEthAmountFlow.value)
        assertEquals(0L, KaspaPreferenceManager.defaultAmountFlow.value)
    }

    @Test
    fun recordBaseTipSentRefusesInvalidInputsAndAccountMismatch() {
        val validRecipient = "22".repeat(32)
        val validTx = "0x" + "ab".repeat(32)
        val validBaseAddr = "0xd8dA6BF26964aF9D7eEd9e03E53415D37aA96045"

        assertFalse(
            FeedNetwork.recordBaseTipSent(
                context = context,
                postId = null,
                recipientPubkey = validRecipient,
                asset = AssetId.KAS,
                txHash = validTx,
                recipientBaseAddress = validBaseAddr,
                amountUnits = BigInteger.ONE,
                expectedAccountPubkey = "11".repeat(32)
            )
        )
        assertFalse(
            FeedNetwork.recordBaseTipSent(
                context = context,
                postId = null,
                recipientPubkey = validRecipient,
                asset = AssetId.USDC_BASE,
                txHash = validTx,
                recipientBaseAddress = validBaseAddr,
                amountUnits = BigInteger.ZERO,
                expectedAccountPubkey = "11".repeat(32)
            )
        )
        assertFalse(
            FeedNetwork.recordBaseTipSent(
                context = context,
                postId = null,
                recipientPubkey = validRecipient,
                asset = AssetId.USDC_BASE,
                txHash = "not-a-hash",
                recipientBaseAddress = validBaseAddr,
                amountUnits = BigInteger.ONE,
                expectedAccountPubkey = "11".repeat(32)
            )
        )
        assertFalse(
            FeedNetwork.recordBaseTipSent(
                context = context,
                postId = null,
                recipientPubkey = validRecipient,
                asset = AssetId.USDC_BASE,
                txHash = validTx,
                recipientBaseAddress = validBaseAddr,
                amountUnits = BigInteger.valueOf(1_000_000L),
                expectedAccountPubkey = "11".repeat(32)
            )
        )
    }
}
