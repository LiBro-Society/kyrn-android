package app.kyrn.swap

enum class SwapAsset(
    val symbol: String,
    val displayName: String,
    val networkLabel: String,
    val decimals: Int,
    val nearAssetId: String
) {
    USDC_BASE(
        symbol = "USDC",
        displayName = "USDC (Base)",
        networkLabel = "Base",
        decimals = 6,
        nearAssetId = "nep141:base-0x833589fcd6edb6e08f4c7c32d4f71b54bda02913.omft.near"
    ),
    ETH_BASE(
        symbol = "ETH",
        displayName = "ETH (Base)",
        networkLabel = "Base",
        decimals = 18,
        nearAssetId = "nep141:base.omft.near"
    ),
    BTC(
        symbol = "BTC",
        displayName = "Bitcoin",
        networkLabel = "Bitcoin",
        decimals = 8,
        nearAssetId = "nep141:btc.omft.near"
    ),
    SOL(
        symbol = "SOL",
        displayName = "Solana",
        networkLabel = "Solana",
        decimals = 9,
        nearAssetId = "nep141:sol.omft.near"
    ),
    USDC_SOL(
        symbol = "USDC",
        displayName = "USDC (Solana)",
        networkLabel = "Solana",
        decimals = 6,
        nearAssetId = "nep141:sol-5ce3bf3a31af18be40ba30f721101b4341690186.omft.near"
    ),
    ETH(
        symbol = "ETH",
        displayName = "Ethereum",
        networkLabel = "Ethereum",
        decimals = 18,
        nearAssetId = "nep141:eth.omft.near"
    ),
    ZEC(
        symbol = "ZEC",
        displayName = "Zcash",
        networkLabel = "Zcash",
        decimals = 8,
        nearAssetId = "nep141:zec.omft.near"
    ),
    DOGE(
        symbol = "DOGE",
        displayName = "Dogecoin",
        networkLabel = "Dogecoin",
        decimals = 8,
        nearAssetId = "nep141:doge.omft.near"
    );

    val isEvmAddress: Boolean
        get() = this == USDC_BASE || this == ETH_BASE || this == ETH

    val chipLabel: String
        get() = when (this) {
            USDC_SOL -> "USDC (Sol)"
            USDC_BASE -> "USDC (Base)"
            else -> symbol
        }

    val refundPromptName: String
        get() = if (this == ZEC) "Zcash (t1/t3)" else displayName

    companion object {
        fun fromStored(name: String?): SwapAsset? =
            entries.firstOrNull { it.name.equals(name?.trim(), ignoreCase = true) }
    }
}

enum class SwapProvider(val displayName: String) {
    NEAR_INTENTS("NEAR Intents");

    companion object {
        fun fromStored(name: String?): SwapProvider? =
            entries.firstOrNull { it.name.equals(name?.trim(), ignoreCase = true) }
    }
}

enum class SwapStatus(val isTerminal: Boolean) {
    WAITING(false),
    SWAPPING(false),
    DONE(true),
    EXPIRED(true),
    REFUNDED(true),
    FAILED(true);

    companion object {
        fun fromStored(name: String?): SwapStatus =
            entries.firstOrNull { it.name.equals(name?.trim(), ignoreCase = true) } ?: WAITING
    }
}

data class SwapQuote(
    val provider: SwapProvider,
    val providerLabel: String,
    val sourceAsset: SwapAsset,
    val destAsset: SwapAsset,
    val sendAmount: String,
    val expectedReceiveAmount: String,
    val estimatedSeconds: Int? = null
)

data class SwapTrade(
    val tradeId: String,
    val ownerPubkey: String,
    val provider: SwapProvider,
    val providerLabel: String,
    val sourceAsset: SwapAsset,
    val destAsset: SwapAsset,
    val sendAmount: String,
    val expectedReceiveAmount: String,
    val depositAddress: String,
    val destinationAddress: String,
    val refundAddress: String? = null,
    val status: SwapStatus = SwapStatus.WAITING,
    val createdAtMs: Long,
    val expiresAtMs: Long? = null,
    val supportUrl: String? = null,
    val updatedAtMs: Long = createdAtMs
)

sealed class SwapResult<out T> {
    data class Ok<T>(val value: T) : SwapResult<T>()
    data class Err(val message: String, val retryable: Boolean = true) : SwapResult<Nothing>()
}
