package app.kyrn.base

import app.kyrn.wallet.AssetId
import java.math.BigInteger

object BaseConstants {
    const val CHAIN_ID: Long = 8453L
    val CHAIN_ID_BIG: BigInteger = BigInteger.valueOf(CHAIN_ID)
    const val CHAIN_ID_HEX: String = "0x2105"

    const val DERIVATION_PATH: String = "m/44'/60'/0'/0/0"
    const val EIP1559_TX_TYPE: Byte = 0x02

    const val USDC_CONTRACT: String = "0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913"
    const val USDC_DECIMALS: Int = 6
    const val GAS_PRICE_ORACLE_CONTRACT: String = "0x420000000000000000000000000000000000000F"
    const val ZERO_ADDRESS: String = "0x0000000000000000000000000000000000000000"

    const val SELECTOR_TRANSFER: String = "0xa9059cbb"
    const val SELECTOR_BALANCE_OF: String = "0x70a08231"
    const val SELECTOR_GET_L1_FEE: String = "0x49948e0e"
    const val SELECTOR_GET_L1_FEE_UPPER_BOUND: String = "0xf1c7a58b"
    const val ERC20_TRANSFER_TOPIC: String =
        "0xddf252ad1be2c89b69c2b068fc378daa952ba7f163c4a11628f55a4df523b3ef"

    val MAX_TOTAL_FEE_WEI: BigInteger = BigInteger.valueOf(100_000_000_000_000L)

    val MIN_ETH_RESERVE_WEI: BigInteger = BigInteger.valueOf(20_000_000_000_000L)

    val MIN_COUNTED_TIP_USDC_UNITS: BigInteger = BigInteger.valueOf(10_000L)

    val MIN_COUNTED_TIP_ETH_WEI: BigInteger = BigInteger.valueOf(5_000_000_000_000L)

    fun minCountedTipUnits(asset: AssetId): BigInteger? = when (asset) {
        AssetId.USDC_BASE -> MIN_COUNTED_TIP_USDC_UNITS
        AssetId.ETH_BASE -> MIN_COUNTED_TIP_ETH_WEI
        AssetId.KAS -> null
    }

    fun meetsTipFloor(asset: AssetId, units: BigInteger): Boolean {
        val floor = minCountedTipUnits(asset) ?: return false
        return units >= floor
    }

    const val ETH_RESERVE_USDC_FEE_MULTIPLIER: Int = 2

    const val LOW_ETH_WARNING_USDC_TRANSFERS: Int = 3

    const val FEES_TOO_HIGH_MESSAGE: String =
        "Network fees are unusually high right now. Try again later."

    val ETH_SEND_MIN_GAS_LIMIT: BigInteger = BigInteger.valueOf(21_000L)
    val ETH_SEND_MAX_GAS_LIMIT: BigInteger = BigInteger.valueOf(100_000L)
    val USDC_TRANSFER_MIN_GAS_LIMIT: BigInteger = BigInteger.valueOf(30_000L)
    val USDC_TRANSFER_MAX_GAS_LIMIT: BigInteger = BigInteger.valueOf(200_000L)

    val MAX_UINT256: BigInteger = BigInteger.ONE.shiftLeft(256).subtract(BigInteger.ONE)

    fun transferSelectorBytes(): ByteArray =
        byteArrayOf(0xa9.toByte(), 0x05, 0x9c.toByte(), 0xbb.toByte())

    fun balanceOfSelectorBytes(): ByteArray =
        byteArrayOf(0x70, 0xa0.toByte(), 0x82.toByte(), 0x31)

    fun getL1FeeSelectorBytes(): ByteArray =
        byteArrayOf(0x49, 0x94.toByte(), 0x8e.toByte(), 0x0e)

    fun getL1FeeUpperBoundSelectorBytes(): ByteArray =
        byteArrayOf(0xf1.toByte(), 0xc7.toByte(), 0xa5.toByte(), 0x8b.toByte())
}
