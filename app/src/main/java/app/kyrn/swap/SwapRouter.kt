package app.kyrn.swap

class SwapRouter(
    private val nearClient: NearIntentsClient = NearIntentsClient()
) {
    companion object {
        const val STATUS_POLL_INTERVAL_MS = 15_000L
        const val MAX_STATUS_POLLS = 120

        fun sourceOptionsFor(dest: SwapAsset): List<SwapAsset> = when (dest) {
            SwapAsset.USDC_BASE -> listOf(
                SwapAsset.BTC,
                SwapAsset.SOL,
                SwapAsset.USDC_SOL,
                SwapAsset.ETH,
                SwapAsset.ZEC,
                SwapAsset.DOGE
            )
            SwapAsset.ETH_BASE -> listOf(
                SwapAsset.BTC,
                SwapAsset.SOL,
                SwapAsset.USDC_SOL,
                SwapAsset.ETH,
                SwapAsset.ZEC,
                SwapAsset.DOGE,
                SwapAsset.USDC_BASE
            )
            else -> emptyList()
        }

        fun requiresManualRefundAddress(source: SwapAsset): Boolean = !source.isEvmAddress
    }

    fun fetchQuote(
        source: SwapAsset,
        dest: SwapAsset,
        sendAmount: String,
        destinationAddress: String,
        refundAddress: String?
    ): SwapResult<SwapQuote> {
        if (source == dest) return SwapResult.Err("Choose a different source coin.", retryable = false)
        return nearClient.fetchQuote(
            source = source,
            dest = dest,
            sendAmount = sendAmount,
            destinationAddress = destinationAddress,
            refundAddress = refundAddress.orEmpty()
        )
    }

    fun createTrade(
        ownerPubkey: String,
        quote: SwapQuote,
        destinationAddress: String,
        refundAddress: String?
    ): SwapResult<SwapTrade> = nearClient.createTrade(
        ownerPubkey = ownerPubkey,
        source = quote.sourceAsset,
        dest = quote.destAsset,
        sendAmount = quote.sendAmount,
        destinationAddress = destinationAddress,
        refundAddress = refundAddress.orEmpty()
    )

    fun refreshStatus(trade: SwapTrade): SwapResult<SwapStatus> =
        nearClient.fetchStatus(trade.depositAddress)
}
