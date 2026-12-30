package app.kyrn.swap

import app.kyrn.net.HttpClientProvider
import app.kyrn.net.TorNotReadyException
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.TimeUnit

class NearIntentsClient(
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val clientProvider: () -> OkHttpClient = { HttpClientProvider.httpClient() },
    private val nowMsProvider: () -> Long = { System.currentTimeMillis() }
) {
    companion object {
        const val DEFAULT_BASE_URL = "https://1click.chaindefuser.com"
        private const val SLIPPAGE_BPS = 100
        private const val DEADLINE_MINUTES = 30L
        private const val SWAP_HTTP_TIMEOUT_SECONDS = 25L
        private const val DRY_PLACEHOLDER_EVM = "0x1111111111111111111111111111111111111111"
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    }

    fun fetchQuote(
        source: SwapAsset,
        dest: SwapAsset,
        sendAmount: String,
        destinationAddress: String,
        refundAddress: String
    ): SwapResult<SwapQuote> {
        val originId = source.nearAssetId
        val destId = dest.nearAssetId
        val parsedAmount = SwapValidators.parsePositiveAmount(sendAmount)
            ?: return SwapResult.Err("Enter a valid amount", retryable = false)
        val formattedSend = SwapValidators.formatPositiveAmount(parsedAmount, source.decimals.coerceAtMost(8))
            ?: return SwapResult.Err("Amount is too small", retryable = false)
        val baseUnits = SwapValidators.toBaseUnits(parsedAmount, source.decimals)
            ?: return SwapResult.Err("Amount is too small", retryable = false)
        if (!SwapValidators.isValidAddress(dest, destinationAddress)) {
            return SwapResult.Err("Destination address unavailable", retryable = false)
        }
        val dryRecipient = if (dest.isEvmAddress) DRY_PLACEHOLDER_EVM else destinationAddress.trim()
        val effectiveRefund = defaultDryRefundAddress(source)

        val body = buildQuoteBody(
            dry = true,
            originAssetId = originId,
            destAssetId = destId,
            amountUnits = baseUnits.toString(),
            recipient = dryRecipient,
            refundTo = effectiveRefund
        )
        return when (val http = postJson("$baseUrl/v0/quote", body)) {
            is SwapResult.Ok -> parseDryQuote(http.value, source, dest, formattedSend)
            is SwapResult.Err -> http
        }
    }

    fun createTrade(
        ownerPubkey: String,
        source: SwapAsset,
        dest: SwapAsset,
        sendAmount: String,
        destinationAddress: String,
        refundAddress: String
    ): SwapResult<SwapTrade> {
        val originId = source.nearAssetId
        val destId = dest.nearAssetId
        val parsedAmount = SwapValidators.parsePositiveAmount(sendAmount)
            ?: return SwapResult.Err("Enter a valid amount", retryable = false)
        val formattedSend = SwapValidators.formatPositiveAmount(parsedAmount, source.decimals.coerceAtMost(8))
            ?: return SwapResult.Err("Amount is too small", retryable = false)
        val baseUnits = SwapValidators.toBaseUnits(parsedAmount, source.decimals)
            ?: return SwapResult.Err("Amount is too small", retryable = false)
        val cleanDest = destinationAddress.trim()
        val cleanRefund = refundAddress.trim()
        if (!SwapValidators.isValidAddress(dest, cleanDest)) {
            return SwapResult.Err("Destination address unavailable", retryable = false)
        }
        if (!SwapValidators.isValidAddress(source, cleanRefund)) {
            return SwapResult.Err("Enter a valid ${source.refundPromptName} refund address", retryable = false)
        }

        val body = buildQuoteBody(
            dry = false,
            originAssetId = originId,
            destAssetId = destId,
            amountUnits = baseUnits.toString(),
            recipient = cleanDest,
            refundTo = cleanRefund
        )
        return when (val http = postJson("$baseUrl/v0/quote", body)) {
            is SwapResult.Ok -> parseLiveTrade(
                rawJson = http.value,
                ownerPubkey = ownerPubkey,
                source = source,
                dest = dest,
                sendAmount = formattedSend,
                expectedDestination = cleanDest,
                refundAddress = cleanRefund
            )
            is SwapResult.Err -> http
        }
    }

    fun fetchStatus(depositAddress: String): SwapResult<SwapStatus> {
        val clean = depositAddress.trim()
        if (clean.isEmpty() || clean.length > SwapValidators.MAX_ADDRESS_LENGTH || clean.any { it.isWhitespace() || it.isISOControl() }) {
            return SwapResult.Err("Invalid deposit address", retryable = false)
        }
        val url = "$baseUrl/v0/status?depositAddress=${URLEncoder.encode(clean, "UTF-8")}"
        return when (val http = getJson(url)) {
            is SwapResult.Ok -> parseStatus(http.value)
            is SwapResult.Err -> http
        }
    }

    internal fun parseDryQuote(
        rawJson: String,
        source: SwapAsset,
        dest: SwapAsset,
        sendAmount: String
    ): SwapResult<SwapQuote> = try {
        val root = SwapValidators.parseJsonBounded(rawJson)?.takeIf { it.isJsonObject }?.asJsonObject
            ?: return SwapResult.Err("Invalid quote response from provider.")
        val quoteObj = root.safeObject("quote")
        if (quoteObj == null) {
            val msg = SwapValidators.sanitizeDisplayMessage(root.safeString("message"))
            return SwapResult.Err(msg ?: "Invalid quote response from provider.", retryable = msg == null)
        }
        val amountOutFormatted = quoteObj.safeString("amountOutFormatted")
            ?.let { SwapValidators.parsePositiveAmount(it)?.let { bd -> SwapValidators.formatPositiveAmount(bd, 6) } }
            ?: quoteObj.safeString("amountOut")
                ?.let { SwapValidators.fromBaseUnits(it, dest.decimals, displayDecimals = 6) }
            ?: return SwapResult.Err("Quote did not include a valid receive amount.")
        val estSec = quoteObj.safeInt("timeEstimate")?.takeIf { it in 1..86_400 }
        SwapResult.Ok(
            SwapQuote(
                provider = SwapProvider.NEAR_INTENTS,
                providerLabel = "NEAR Intents",
                sourceAsset = source,
                destAsset = dest,
                sendAmount = sendAmount,
                expectedReceiveAmount = amountOutFormatted,
                estimatedSeconds = estSec
            )
        )
    } catch (_: Exception) {
        SwapResult.Err("Invalid quote response from provider.")
    }

    internal fun parseLiveTrade(
        rawJson: String,
        ownerPubkey: String,
        source: SwapAsset,
        dest: SwapAsset,
        sendAmount: String,
        expectedDestination: String,
        refundAddress: String
    ): SwapResult<SwapTrade> = try {
        val root = SwapValidators.parseJsonBounded(rawJson)?.takeIf { it.isJsonObject }?.asJsonObject
            ?: return SwapResult.Err("Invalid trade response from provider.")
        val quoteObj = root.safeObject("quote")
        if (quoteObj == null) {
            val msg = SwapValidators.sanitizeDisplayMessage(root.safeString("message"))
            return SwapResult.Err(msg ?: "Invalid trade response from provider.", retryable = msg == null)
        }
        val depositAddr = quoteObj.safeString("depositAddress")
        if (!SwapValidators.isValidAddress(source, depositAddr)) {
            return SwapResult.Err("Provider returned an invalid deposit address.")
        }
        val memoEl = quoteObj.get("depositMemo")
        if (memoEl != null && !memoEl.isJsonNull) {
            val memoStr = if (memoEl.isJsonPrimitive && memoEl.asJsonPrimitive.isString) memoEl.asString.trim() else "UNSUPPORTED"
            if (memoStr.isNotEmpty()) {
                return SwapResult.Err("Deposits requiring a memo are not supported.", retryable = false)
            }
        }
        val reqObj = root.safeObject("quoteRequest")
            ?: return SwapResult.Err("Provider response missing quote request confirmation.")
        val echoedRecipient = reqObj.safeString("recipient")
        if (echoedRecipient == null || !SwapValidators.addressesMatch(dest, expectedDestination, echoedRecipient)) {
            return SwapResult.Err("Provider destination address mismatch.")
        }
        val echoedRefund = reqObj.safeString("refundTo")
        if (echoedRefund == null || !SwapValidators.addressesMatch(source, refundAddress, echoedRefund)) {
            return SwapResult.Err("Provider refund address mismatch.")
        }
        if (reqObj.safeString("originAsset") != source.nearAssetId) {
            return SwapResult.Err("Provider source asset mismatch.")
        }
        if (reqObj.safeString("destinationAsset") != dest.nearAssetId) {
            return SwapResult.Err("Provider destination asset mismatch.")
        }
        if (reqObj.safeString("recipientType") != "DESTINATION_CHAIN") {
            return SwapResult.Err("Provider settlement mode mismatch.")
        }
        if (reqObj.safeString("refundType") != "ORIGIN_CHAIN") {
            return SwapResult.Err("Provider refund mode mismatch.")
        }
        val expectedOut = quoteObj.safeString("amountOutFormatted")
            ?.let { SwapValidators.parsePositiveAmount(it)?.let { bd -> SwapValidators.formatPositiveAmount(bd, 6) } }
            ?: quoteObj.safeString("amountOut")
                ?.let { SwapValidators.fromBaseUnits(it, dest.decimals, displayDecimals = 6) }
            ?: return SwapResult.Err("Trade response missing valid receive amount.")
        val deadlineMs = quoteObj.safeString("deadline")?.let { SwapValidators.parseIsoTimestampMs(it) }
        val now = nowMsProvider()
        val tradeId = SwapValidators.sanitizeTradeId(depositAddr!!)
            ?: return SwapResult.Err("Invalid trade identifier.")
        val supportUrl = "https://explorer.near-intents.org/transactions/${URLEncoder.encode(depositAddr, "UTF-8")}"
            .takeIf { SwapValidators.isSafeSupportUrl(it) }

        SwapResult.Ok(
            SwapTrade(
                tradeId = tradeId,
                ownerPubkey = ownerPubkey.trim().lowercase(),
                provider = SwapProvider.NEAR_INTENTS,
                providerLabel = "NEAR Intents",
                sourceAsset = source,
                destAsset = dest,
                sendAmount = sendAmount,
                expectedReceiveAmount = expectedOut,
                depositAddress = depositAddr,
                destinationAddress = expectedDestination,
                refundAddress = refundAddress,
                status = SwapStatus.WAITING,
                createdAtMs = now,
                expiresAtMs = deadlineMs,
                supportUrl = supportUrl,
                updatedAtMs = now
            )
        )
    } catch (_: Exception) {
        SwapResult.Err("Invalid trade response from provider.")
    }

    internal fun parseStatus(rawJson: String): SwapResult<SwapStatus> = try {
        val root = SwapValidators.parseJsonBounded(rawJson)?.takeIf { it.isJsonObject }?.asJsonObject
            ?: return SwapResult.Err("Invalid status response.")
        val rawStatus = root.safeString("status")?.trim()?.uppercase()
            ?: return SwapResult.Err("Status field missing.")
        val mapped = when (rawStatus) {
            "PENDING_DEPOSIT", "AWAITING_DEPOSIT" -> SwapStatus.WAITING
            "KNOWN_DEPOSIT_TX", "PROCESSING", "INCOMPLETE_DEPOSIT" -> SwapStatus.SWAPPING
            "SUCCESS", "COMPLETED" -> SwapStatus.DONE
            "REFUNDED" -> SwapStatus.REFUNDED
            "EXPIRED" -> SwapStatus.EXPIRED
            "FAILED" -> SwapStatus.FAILED
            else -> return SwapResult.Err("Unrecognized status.")
        }
        SwapResult.Ok(mapped)
    } catch (_: Exception) {
        SwapResult.Err("Invalid status response.")
    }

    private fun buildQuoteBody(
        dry: Boolean,
        originAssetId: String,
        destAssetId: String,
        amountUnits: String,
        recipient: String,
        refundTo: String
    ): String {
        val deadline = Instant.ofEpochMilli(nowMsProvider())
            .plus(DEADLINE_MINUTES, ChronoUnit.MINUTES)
            .toString()
        val o = JsonObject().apply {
            addProperty("dry", dry)
            addProperty("swapType", "EXACT_INPUT")
            addProperty("slippageTolerance", SLIPPAGE_BPS)
            addProperty("originAsset", originAssetId)
            addProperty("depositType", "ORIGIN_CHAIN")
            addProperty("destinationAsset", destAssetId)
            addProperty("amount", amountUnits)
            addProperty("refundTo", refundTo)
            addProperty("refundType", "ORIGIN_CHAIN")
            addProperty("recipient", recipient)
            addProperty("recipientType", "DESTINATION_CHAIN")
            addProperty("deadline", deadline)
        }
        return o.toString()
    }

    private fun defaultDryRefundAddress(source: SwapAsset): String = when (source) {
        SwapAsset.BTC -> "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4"
        SwapAsset.SOL, SwapAsset.USDC_SOL -> "So11111111111111111111111111111111111111112"
        SwapAsset.ZEC -> "t1LzSPwr2UDuWyG9N8zg7RkABCTzVcXAmDD"
        SwapAsset.DOGE -> "DDogepartyxxxxxxxxxxxxxxxxxxw1dfzr"
        SwapAsset.ETH, SwapAsset.USDC_BASE, SwapAsset.ETH_BASE -> DRY_PLACEHOLDER_EVM
    }

    private fun postJson(url: String, jsonBody: String): SwapResult<String> {
        val req = Request.Builder()
            .url(url)
            .post(jsonBody.toRequestBody(JSON_MEDIA))
            .header("Accept", "application/json")
            .build()
        return executeBounded(req)
    }

    private fun getJson(url: String): SwapResult<String> {
        val req = Request.Builder()
            .url(url)
            .get()
            .header("Accept", "application/json")
            .build()
        return executeBounded(req)
    }

    private fun executeBounded(req: Request): SwapResult<String> = try {
        val client = clientProvider().newBuilder()
            .callTimeout(SWAP_HTTP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(SWAP_HTTP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
        client.newCall(req).execute().use { resp ->
            if (resp.code == 403) {
                return SwapResult.Err("Swap provider blocked this connection (HTTP 403). Wait a moment and retry.")
            }
            if (resp.code == 429) {
                return SwapResult.Err("Too many requests. Wait a moment and try again.")
            }
            if (!resp.isSuccessful && resp.code !in 400..499) {
                return SwapResult.Err("Swap provider returned HTTP ${resp.code}. Try again shortly.")
            }
            val source = resp.body.source()
            source.request((SwapValidators.MAX_RESPONSE_BYTES + 1).toLong())
            if (source.buffer.size > SwapValidators.MAX_RESPONSE_BYTES) {
                return SwapResult.Err("Invalid response size from swap provider.")
            }
            SwapResult.Ok(source.buffer.clone().readUtf8())
        }
    } catch (_: TorNotReadyException) {
        SwapResult.Err("Tor is still connecting. Wait a moment and try again.")
    } catch (_: SocketTimeoutException) {
        SwapResult.Err("Request timed out. Tap to try again.")
    } catch (_: IOException) {
        SwapResult.Err("Could not reach swap provider. Check your connection and try again.")
    } catch (_: Exception) {
        SwapResult.Err("Swap provider unavailable. Try again shortly.")
    }

    private fun JsonObject.safeObject(key: String): JsonObject? =
        get(key)?.takeIf { it.isJsonObject }?.asJsonObject

    private fun JsonObject.safeString(key: String): String? {
        val el: JsonElement = get(key) ?: return null
        return if (el.isJsonPrimitive && el.asJsonPrimitive.isString) el.asString else null
    }

    private fun JsonObject.safeInt(key: String): Int? {
        val el: JsonElement = get(key) ?: return null
        if (!el.isJsonPrimitive || !el.asJsonPrimitive.isNumber) return null
        return runCatching { el.asInt }.getOrNull()
    }
}
