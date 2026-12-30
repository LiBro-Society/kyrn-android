package app.kyrn.swap

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

class SwapValidatorsMalformedInputTest {
    private val validBase = "0x1dD9058722aBEE7Eb7c24B7270c5F88D342E2e90"
    private val validBtc = "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4"
    private val validSol = "So11111111111111111111111111111111111111112"
    private val validZecT1 = "t1LzSPwr2UDuWyG9N8zg7RkABCTzVcXAmDD"
    private val validZecT3 = "t3Vz22vK5z2LcKEdg16Yv4FFneEL1zg9ojd"
    private val validDoge = "DDogepartyxxxxxxxxxxxxxxxxxxw1dfzr"

    @Test
    fun fixedSeedMalformedJsonAndStructuralTypeMutationsNeverCrashOrAccept() {
        val rng = Random(0x5A12_0121L)
        val near = NearIntentsClient(baseUrl = "https://example.invalid")

        val structuralPayloads = listOf(
            """{"quote": null, "message": "bad"}""",
            """{"quote": [], "quoteRequest": []}""",
            """{"quote": "string", "quoteRequest": 123}""",
            """{"quote": {"depositAddress": 12345, "depositMemo": {}, "amountOutFormatted": true}, "quoteRequest": {"recipient": []}}""",
            """{"status": null}""",
            """{"status": 123}""",
            """[null]""",
            """[]"""
        )
        for ((idx, payload) in structuralPayloads.withIndex()) {
            assertTrue("Near dry quote must reject structural #$idx", near.parseDryQuote(payload, SwapAsset.BTC, SwapAsset.USDC_BASE, "0.01") is SwapResult.Err)
            assertTrue("Near live trade must reject structural #$idx", near.parseLiveTrade(payload, "a".repeat(64), SwapAsset.BTC, SwapAsset.USDC_BASE, "0.01", validBase, validBtc) is SwapResult.Err)
            assertTrue("Near status must reject structural #$idx", near.parseStatus(payload) is SwapResult.Err)
        }
        val liveOnlyRejects = listOf(
            """{"quote": {"depositAddress": "$validBtc", "depositMemo": ["tag"], "amountOutFormatted": "10"}, "quoteRequest": {"recipient": "$validBase"}}""",
            """{"quote": {"depositAddress": "$validBtc", "amountOutFormatted": "10"}}"""
        )
        for ((idx, payload) in liveOnlyRejects.withIndex()) {
            assertTrue("Near live trade must reject live-only #$idx", near.parseLiveTrade(payload, "a".repeat(64), SwapAsset.BTC, SwapAsset.USDC_BASE, "0.01", validBase, validBtc) is SwapResult.Err)
        }

        val alphabet = "{}[]\":,0123456789abcdefABCDEF.-+eE\\/\n\r\t\u0000\u202E"
        repeat(250) { i ->
            val len = rng.nextInt(512)
            val sb = StringBuilder(len)
            repeat(len) { sb.append(alphabet[rng.nextInt(alphabet.length)]) }
            val mutated = sb.toString()

            SwapValidators.parseJsonBounded(mutated)
            assertTrue("Near dry quote must not accept random junk #$i", near.parseDryQuote(mutated, SwapAsset.BTC, SwapAsset.USDC_BASE, "0.01") is SwapResult.Err)
            assertTrue("Near live trade must not accept random junk #$i", near.parseLiveTrade(mutated, "a".repeat(64), SwapAsset.BTC, SwapAsset.USDC_BASE, "0.01", validBase, validBtc) is SwapResult.Err)
            assertTrue("Near status must not accept random junk #$i", near.parseStatus(mutated) is SwapResult.Err)
        }
    }

    @Test
    fun oversizedAndDeeplyNestedJsonRejected() {
        val huge = "{\"a\":\"" + "x".repeat(SwapValidators.MAX_RESPONSE_BYTES + 32) + "\"}"
        assertNull(SwapValidators.parseJsonBounded(huge))

        val deep = "{\"a\":".repeat(SwapValidators.MAX_JSON_DEPTH + 4) + "1" + "}".repeat(SwapValidators.MAX_JSON_DEPTH + 4)
        assertNull(SwapValidators.parseJsonBounded(deep))

        assertNotNull(SwapValidators.parseJsonBounded("""{"ok":true}"""))
    }

    @Test
    fun amountValidationRejectsInvalidScientificZeroNegativeHugeAndDust() {
        assertNull(SwapValidators.parsePositiveAmount(null))
        assertNull(SwapValidators.parsePositiveAmount(""))
        assertNull(SwapValidators.parsePositiveAmount("0"))
        assertNull(SwapValidators.parsePositiveAmount("0.000000"))
        assertNull(SwapValidators.parsePositiveAmount("-1.5"))
        assertNull(SwapValidators.parsePositiveAmount("+1.5"))
        assertNull(SwapValidators.parsePositiveAmount("1e5"))
        assertNull(SwapValidators.parsePositiveAmount("NaN"))
        assertNull(SwapValidators.parsePositiveAmount("Infinity"))
        assertNull(SwapValidators.parsePositiveAmount("1000000001"))
        assertNull(SwapValidators.parsePositiveAmount("1.0000000000000000001"))
        assertNull(SwapValidators.formatPositiveAmount(SwapValidators.parsePositiveAmount("0.0000001")!!, maxDecimals = 6))

        assertEquals("1.25", SwapValidators.formatPositiveAmount(SwapValidators.parsePositiveAmount("1.2500")!!))
        assertEquals("1500000", SwapValidators.toBaseUnits(SwapValidators.parsePositiveAmount("1.5")!!, 6)?.toString())
        assertEquals("4.99609", SwapValidators.fromBaseUnits("4996090", 6))
    }

    @Test
    fun addressChecksumsEnforcedForEvmBtcSolZecAndDoge() {
        val zeroBase = "0x" + "0".repeat(40)
        val badChecksumBase = "0x1dD9058722aBEE7Eb7c24B7270c5F88D342E2E90"

        assertTrue(SwapValidators.isValidAddress(SwapAsset.USDC_BASE, validBase))
        assertTrue(SwapValidators.isValidAddress(SwapAsset.USDC_BASE, validBase.lowercase()))
        assertFalse(SwapValidators.isValidAddress(SwapAsset.USDC_BASE, badChecksumBase))
        assertFalse(SwapValidators.isValidAddress(SwapAsset.USDC_BASE, zeroBase))
        assertFalse(SwapValidators.isValidAddress(SwapAsset.USDC_BASE, validBtc))
        assertFalse(SwapValidators.isValidAddress(SwapAsset.USDC_BASE, "$validBase\n"))
        assertFalse(SwapValidators.isValidAddress(SwapAsset.USDC_BASE, "$validBase\u202E"))

        assertTrue(SwapValidators.isValidAddress(SwapAsset.BTC, validBtc))
        assertFalse(SwapValidators.isValidAddress(SwapAsset.BTC, "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t5"))
        assertFalse(SwapValidators.isValidAddress(SwapAsset.BTC, "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3to"))
        assertFalse(SwapValidators.isValidAddress(SwapAsset.BTC, "bitcoin:$validBtc"))

        assertTrue(SwapValidators.isValidAddress(SwapAsset.SOL, validSol))
        assertFalse(SwapValidators.isValidAddress(SwapAsset.SOL, "1".repeat(32)))
        assertFalse(SwapValidators.isValidAddress(SwapAsset.SOL, "1".repeat(33)))
        assertFalse(SwapValidators.isValidAddress(SwapAsset.SOL, "0OIl".repeat(10)))

        assertTrue(SwapValidators.isValidAddress(SwapAsset.ZEC, validZecT1))
        assertTrue(SwapValidators.isValidAddress(SwapAsset.ZEC, validZecT3))
        assertFalse(SwapValidators.isValidAddress(SwapAsset.ZEC, "t1Hsc1LR8yKnbbe3twRp88p6vFfC5t7DLbs"))
        assertFalse(SwapValidators.isValidAddress(SwapAsset.ZEC, "t1LzSPwr2UDuWyG9N8zg7RkABCTzVcXAmDE"))
        assertFalse(SwapValidators.isValidAddress(SwapAsset.ZEC, "u1l9f0xzgunj32v23846256484476832828"))
        assertFalse(SwapValidators.isValidAddress(SwapAsset.ZEC, validBtc))
        assertFalse(SwapValidators.isValidAddress(SwapAsset.ZEC, validDoge))

        assertTrue(SwapValidators.isValidAddress(SwapAsset.DOGE, validDoge))
        assertTrue(SwapValidators.isValidAddress(SwapAsset.DOGE, "9szs7vhcCrck8ytpKEG42VpinAcAm8N1Nx"))
        assertFalse(SwapValidators.isValidAddress(SwapAsset.DOGE, "DDogepartyxxxxxxxxxxxxxxxxxxw1dfzs"))
        assertFalse(SwapValidators.isValidAddress(SwapAsset.DOGE, validBtc))
        assertFalse(SwapValidators.isValidAddress(SwapAsset.DOGE, validZecT1))

        assertTrue(SwapValidators.addressesMatch(SwapAsset.USDC_BASE, validBase, validBase.lowercase()))
        assertFalse(SwapValidators.addressesMatch(SwapAsset.USDC_BASE, validBase, "0x1dD9058722aBEE7Eb7c24B7270c5F88D342E2e91"))
    }

    @Test
    fun tradeIdsDisplayMessagesAndSupportUrlsEnforced() {
        assertNull(SwapValidators.sanitizeTradeId("../etc"))
        assertNull(SwapValidators.sanitizeTradeId(".hidden"))
        assertNotNull(SwapValidators.sanitizeTradeId("swap-9988"))

        assertEquals("clean msg", SwapValidators.sanitizeDisplayMessage("clean\u202E\n msg"))

        assertTrue(SwapValidators.isSafeSupportUrl("https://explorer.near-intents.org/transactions/abc123"))
        assertFalse(SwapValidators.isSafeSupportUrl("https://"))
        assertFalse(SwapValidators.isSafeSupportUrl("https://explorer.near-intents.org/\u202Eabc"))
        assertFalse(SwapValidators.isSafeSupportUrl("http://explorer.near-intents.org/transactions/abc123"))
        assertFalse(SwapValidators.isSafeSupportUrl("javascript:alert(1)"))
        assertFalse(SwapValidators.isSafeSupportUrl("https://user:pass@evil.test/x"))
    }
}
