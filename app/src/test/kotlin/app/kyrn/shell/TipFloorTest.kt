package app.kyrn.shell

import app.kyrn.base.BaseConstants
import app.kyrn.wallet.AssetAmount
import app.kyrn.wallet.AssetId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger

class TipFloorTest {
    private val usdcFloor = BigInteger.valueOf(10_000L)
    private val ethFloor = BigInteger("5000000000000")
    private val usdcAvail = AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(10_000_000L))
    private val ethAvail = AssetAmount(AssetId.ETH_BASE, BigInteger("100000000000000"))
    private val ethReserve = AssetAmount(AssetId.ETH_BASE, BigInteger("20000000000000"))

    @Test
    fun floorConstantsAreTheReleaseValues() {
        assertEquals(usdcFloor, BaseConstants.MIN_COUNTED_TIP_USDC_UNITS)
        assertEquals(ethFloor, BaseConstants.MIN_COUNTED_TIP_ETH_WEI)
        assertEquals(usdcFloor, BaseConstants.minCountedTipUnits(AssetId.USDC_BASE))
        assertEquals(ethFloor, BaseConstants.minCountedTipUnits(AssetId.ETH_BASE))
        assertNull(BaseConstants.minCountedTipUnits(AssetId.KAS))
    }

    @Test
    fun countingTableUsdc() {
        val rows = listOf(
            BigInteger.ZERO to false,
            BigInteger.ONE to false,
            usdcFloor.subtract(BigInteger.ONE) to false,
            usdcFloor to true,
            usdcFloor.add(BigInteger.ONE) to true,
            BigInteger.valueOf(1_000_000L) to true
        )
        for ((units, counts) in rows) {
            assertEquals("USDC $units", counts, BaseConstants.meetsTipFloor(AssetId.USDC_BASE, units))
        }
    }

    @Test
    fun countingTableEth() {
        val rows = listOf(
            BigInteger.ONE to false,
            BigInteger("1000000000000") to false,
            ethFloor.subtract(BigInteger.ONE) to false,
            ethFloor to true,
            ethFloor.add(BigInteger.ONE) to true,
            BigInteger("400000000000000") to true
        )
        for ((units, counts) in rows) {
            assertEquals("ETH $units", counts, BaseConstants.meetsTipFloor(AssetId.ETH_BASE, units))
        }
    }

    @Test
    fun kasIsNeverGatedByTheBaseFloor() {
        assertFalse(BaseConstants.meetsTipFloor(AssetId.KAS, BigInteger.valueOf(100_000_000L)))
    }

    @Test
    fun sheetRefusesCustomUsdcBelowTheFloor() {
        assertEquals(
            CustomTipValidation.Invalid("Smallest tip is 0.01 USDC."),
            TipAssetLogic.validateCustomTipAmount("0.009999", AssetId.USDC_BASE, usdcAvail)
        )
        assertEquals(
            CustomTipValidation.Valid(AssetAmount(AssetId.USDC_BASE, usdcFloor)),
            TipAssetLogic.validateCustomTipAmount("0.01", AssetId.USDC_BASE, usdcAvail)
        )
        assertEquals(
            CustomTipValidation.Valid(AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(10_001L))),
            TipAssetLogic.validateCustomTipAmount("0.010001", AssetId.USDC_BASE, usdcAvail)
        )
    }

    @Test
    fun sheetRefusesCustomEthBelowTheFloor() {
        assertEquals(
            CustomTipValidation.Invalid("Smallest tip is 0.000005 ETH."),
            TipAssetLogic.validateCustomTipAmount("0.000004999999999999", AssetId.ETH_BASE, ethAvail, ethReserve)
        )
        assertEquals(
            CustomTipValidation.Valid(AssetAmount(AssetId.ETH_BASE, ethFloor)),
            TipAssetLogic.validateCustomTipAmount("0.000005", AssetId.ETH_BASE, ethAvail, ethReserve)
        )
        assertEquals(
            CustomTipValidation.Valid(AssetAmount(AssetId.ETH_BASE, BigInteger("6000000000000"))),
            TipAssetLogic.validateCustomTipAmount("0.000006", AssetId.ETH_BASE, ethAvail, ethReserve)
        )
    }

    @Test
    fun chatPaymentMayGoBelowTheTipFloor() {
        assertEquals(
            CustomTipValidation.Valid(AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(1_000L))),
            TipAssetLogic.validateCustomTipAmount("0.001", AssetId.USDC_BASE, usdcAvail, applyTipFloor = false)
        )
        assertEquals(
            CustomTipValidation.Valid(AssetAmount(AssetId.ETH_BASE, BigInteger.ONE)),
            TipAssetLogic.validateCustomTipAmount(
                "0.000000000000000001", AssetId.ETH_BASE, ethAvail, ethReserve, applyTipFloor = false
            )
        )
    }

    @Test
    fun kasCustomTipHasNoBaseFloor() {
        val kasAvail = AssetAmount(AssetId.KAS, BigInteger.valueOf(5_000_000_000L))
        assertTrue(TipAssetLogic.validateCustomTipAmount("0.00000001", AssetId.KAS, kasAvail) is CustomTipValidation.Valid)
    }

    @Test
    fun belowFloorMessageIsNullForKas() {
        assertNull(TipAssetLogic.belowTipFloorMessage(AssetId.KAS))
    }
}
