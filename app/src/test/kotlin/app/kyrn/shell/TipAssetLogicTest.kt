package app.kyrn.shell

import app.kyrn.base.BaseConstants
import app.kyrn.base.BaseFeeModel
import app.kyrn.base.BaseFeeQuote
import app.kyrn.base.BasePaymentRecord
import app.kyrn.base.BasePaymentStatus
import app.kyrn.base.BaseSendBlockReason
import app.kyrn.base.BaseSendFailureReason
import app.kyrn.base.BaseSendKind
import app.kyrn.base.BaseSendModel
import app.kyrn.base.BaseSendAmountInput
import app.kyrn.base.BaseSendOutcome
import app.kyrn.base.BaseTipReceipt
import app.kyrn.base.BaseWalletEngine
import app.kyrn.base.BaseWalletSnapshot
import app.kyrn.base.PriceClient
import app.kyrn.base.PriceSnapshot
import app.kyrn.feed.ProfileData
import app.kyrn.feed.ProfileMetadata
import app.kyrn.kaspa.PaymentRecord
import app.kyrn.kaspa.PaymentStatus
import app.kyrn.kaspa.SendOutcome
import app.kyrn.kaspa.core.KaspaUnit
import app.kyrn.nostr.NostrKeyCrypto
import app.kyrn.nostr.NostrEvent
import app.kyrn.nostr.NostrKind
import app.kyrn.wallet.AssetAmount
import app.kyrn.wallet.AssetId
import com.google.gson.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal
import java.math.BigInteger

class TipAssetLogicTest {
    private val validKaspa = "kaspa:qqqsyqcyq5rqwzqfpg9scrgwpugpzysnzs23v9ccrydpk8qarc0jqsxdsp6jf"
    private val badKaspa = "kaspa:qqqsqqcyq5rqwzqfpg9scrgwpugpzysnzs23v9ccrydpk8qarc0jqsxdsp6jf"
    private val validBase = "0xd8dA6BF26964aF9D7eEd9e03E53415D37aA96045"
    private val validBaseLower = validBase.lowercase()
    private val badChecksumBase = "0xd8da6BF26964aF9D7eEd9e03E53415D37aA96045"
    private val zeroBase = "0x0000000000000000000000000000000000000000"
    private val syntheticBasePrivHex = "d224f35c694af7f12be4ba18ac5a9e1ac774633200ab2302d23839cef0a12f03"
    private val syntheticTxHash = "0x" + "ab".repeat(32)
    private val syntheticPostId = "cd".repeat(32)
    private val nowMs = 1_750_000_000_000L

    private fun freshPrices(kas: String = "0.028", eth: String = "3000"): PriceSnapshot =
        PriceSnapshot(
            kasUsd = BigDecimal(kas),
            ethUsd = BigDecimal(eth),
            updatedAtMs = nowMs - 60_000L
        )

    private fun stalePrices(kas: String = "0.028", eth: String = "3000"): PriceSnapshot =
        PriceSnapshot(
            kasUsd = BigDecimal(kas),
            ethUsd = BigDecimal(eth),
            updatedAtMs = nowMs - PriceClient.FRESH_TTL_MS - 1_000L
        )

    private fun feeQuote(
        asset: AssetId = AssetId.USDC_BASE,
        baseFeeWei: Long = 10_000_000L,
        priorityFeeWei: Long = 1_000_000L,
        gasLimit: Long = 65_000L,
        l1Wei: Long = 2_000_000_000_000L
    ): BaseFeeQuote = BaseFeeModel.quote(
        asset = asset,
        baseFeePerGas = BigInteger.valueOf(baseFeeWei),
        maxPriorityFeePerGas = BigInteger.valueOf(priorityFeeWei),
        estimatedGas = BigInteger.valueOf(gasLimit),
        l1FeeUpperBoundWei = BigInteger.valueOf(l1Wei),
        l1FeeWei = BigInteger.valueOf(l1Wei)
    )

    private fun dummyBaseRecord(
        asset: AssetId = AssetId.USDC_BASE,
        amountUnits: BigInteger = BigInteger.valueOf(1_000_000L),
        status: BasePaymentStatus = BasePaymentStatus.CONFIRMED,
        postId: String? = null
    ): BasePaymentRecord = BasePaymentRecord(
        txHash = syntheticTxHash,
        chainId = BaseConstants.CHAIN_ID,
        asset = asset,
        kind = BaseSendKind.TIP,
        nonce = BigInteger.ZERO,
        rawTxHex = "0x02",
        fromAddr = "0x1dD9058722aBEE7Eb7c24B7270c5F88D342E2e90",
        toAddr = validBase,
        amountUnits = amountUnits,
        gasLimit = BigInteger.valueOf(65_000L),
        maxFeePerGas = BigInteger.valueOf(21_000_000L),
        maxPriorityFeePerGas = BigInteger.valueOf(1_000_000L),
        l1FeeCeilingWei = BigInteger.valueOf(2_000_000_000_000L),
        maxFeeWei = BigInteger.valueOf(3_365_000_000_000L),
        status = status,
        statusDetail = null,
        replacedByTxHash = null,
        peerPubkey = "22".repeat(32),
        postId = postId,
        feeSpent = status == BasePaymentStatus.CONFIRMED,
        unknownSinceMs = null,
        rebroadcastCount = 0,
        belowBaseFeeSinceMs = null,
        createdAtMs = nowMs,
        updatedAtMs = nowMs
    )

    private fun dummyKasRecord(status: PaymentStatus = PaymentStatus.ACCEPTED): PaymentRecord = PaymentRecord(
        id = "rec-1",
        txId = "aa".repeat(32),
        fromAddress = validKaspa,
        toAddress = validKaspa,
        amountSompi = 100_000_000L,
        feeSompi = 200_000L,
        status = status,
        createdAtMs = nowMs,
        updatedAtMs = nowMs
    )

    @Test
    fun eligibilityHandlesAddressesAndNull() {
        assertEquals(emptySet<AssetId>(), TipAssetLogic.tipEligibility(null))
        assertFalse(TipAssetLogic.canTip(null))

        val neither = ProfileMetadata.parse("""{"name":"NoAddr"}""")!!
        assertEquals(emptySet<AssetId>(), TipAssetLogic.tipEligibility(neither))
        assertFalse(TipAssetLogic.canTip(neither))

        val kasOnly = ProfileMetadata.parse("""{"name":"Kas","kaspa_address":"$validKaspa"}""")!!
        assertEquals(setOf(AssetId.KAS), TipAssetLogic.tipEligibility(kasOnly))
        assertTrue(TipAssetLogic.canTip(kasOnly))

        val baseOnly = ProfileMetadata.parse("""{"name":"Base","base_address":"$validBaseLower"}""")!!
        assertEquals(
            listOf(AssetId.USDC_BASE, AssetId.ETH_BASE),
            TipAssetLogic.tipEligibility(baseOnly).toList()
        )
        assertTrue(TipAssetLogic.canTip(baseOnly))
        assertEquals(validBase, TipAssetLogic.eligibleBaseAddress(baseOnly))

        val both = ProfileMetadata.parse(
            """{"name":"Both","kaspa_address":"$validKaspa","base_address":"$validBase"}"""
        )!!
        assertEquals(
            listOf(AssetId.USDC_BASE, AssetId.KAS, AssetId.ETH_BASE),
            TipAssetLogic.tipEligibility(both).toList()
        )
        assertTrue(TipAssetLogic.canTip(both))
    }

    @Test
    fun eligibilityRejectsInvalidAddresses() {
        val badKas = ProfileMetadata.parse("""{"kaspa_address":"$badKaspa"}""")!!
        assertEquals(emptySet<AssetId>(), TipAssetLogic.tipEligibility(badKas))

        val badBaseChecksum = ProfileMetadata.parse("""{"base_address":"$badChecksumBase"}""")!!
        assertEquals(emptySet<AssetId>(), TipAssetLogic.tipEligibility(badBaseChecksum))

        val zeroAddr = ProfileMetadata.parse("""{"base_address":"$zeroBase"}""")!!
        assertEquals(emptySet<AssetId>(), TipAssetLogic.tipEligibility(zeroAddr))

        val usdcContractProfile = ProfileData(
            name = "Contract",
            displayName = null,
            about = null,
            picture = null,
            kaspaAddress = null,
            raw = JsonObject(),
            baseAddress = BaseConstants.USDC_CONTRACT
        )
        assertEquals(emptySet<AssetId>(), TipAssetLogic.tipEligibility(usdcContractProfile))
        assertFalse(TipAssetLogic.canTip(usdcContractProfile))
    }

    @Test
    fun eligibilityRejectsBridgedByTagRawFieldOrAbout() {
        val contentBoth = """{"name":"B","kaspa_address":"$validKaspa","base_address":"$validBase"}"""

        val proxyEvent = NostrEvent(
            pubkey = "11".repeat(32),
            createdAt = 1_750_000_000,
            kind = NostrKind.METADATA,
            tags = listOf(listOf("proxy", "at://did:plc:example/app.bsky.actor.profile/self", "atproto")),
            content = contentBoth
        )
        val parsedProxyEvent = ProfileMetadata.parse(proxyEvent)!!
        assertTrue(parsedProxyEvent.hasProxyTag)
        assertEquals(emptySet<AssetId>(), TipAssetLogic.tipEligibility(parsedProxyEvent))
        assertFalse(TipAssetLogic.canTip(parsedProxyEvent))

        val upperProxy = ProfileMetadata.parse(contentBoth, listOf(listOf("PROXY", "https://example.invalid", "activitypub")))!!
        assertTrue(upperProxy.hasProxyTag)
        assertFalse(TipAssetLogic.canTip(upperProxy))

        val rawProxyString = ProfileMetadata.parse(
            """{"kaspa_address":"$validKaspa","base_address":"$validBase","proxy":"https://bridge.example/u"}"""
        )!!
        assertFalse(TipAssetLogic.canTip(rawProxyString))

        val rawProxyFalse = ProfileMetadata.parse(
            """{"kaspa_address":"$validKaspa","proxy":false}"""
        )!!
        assertTrue(TipAssetLogic.canTip(rawProxyFalse))

        val bridgedBsky = ProfileMetadata.parse(
            """{"about":"  bridged from bluesky via relay","kaspa_address":"$validKaspa","base_address":"$validBase"}"""
        )!!
        assertFalse(TipAssetLogic.canTip(bridgedBsky))

        val bridgedMasto = ProfileMetadata.parse(
            """{"about":"\nBRIDGED FROM MASTODON instance","base_address":"$validBase"}"""
        )!!
        assertFalse(TipAssetLogic.canTip(bridgedMasto))

        val normalBio = ProfileMetadata.parse(
            """{"about":"Writer, also on Bluesky and Mastodon","base_address":"$validBase"}"""
        )!!
        assertTrue(TipAssetLogic.canTip(normalBio))
    }

    @Test
    fun recipientGetsLineFormatsOnlyEligibleAssets() {
        assertEquals("", TipAssetLogic.recipientGetsLine(emptySet()))
        assertEquals("Gets KAS", TipAssetLogic.recipientGetsLine(setOf(AssetId.KAS)))
        assertEquals(
            "Gets USDC and ETH",
            TipAssetLogic.recipientGetsLine(setOf(AssetId.ETH_BASE, AssetId.USDC_BASE))
        )
        assertEquals(
            "Gets USDC, KAS and ETH",
            TipAssetLogic.recipientGetsLine(setOf(AssetId.ETH_BASE, AssetId.KAS, AssetId.USDC_BASE))
        )
    }

    @Test
    fun defaultTipAssetFollowsRememberedThenFundedThenFirstSupported() {
        val allThree = setOf(AssetId.KAS, AssetId.USDC_BASE, AssetId.ETH_BASE)
        val baseOnly = setOf(AssetId.USDC_BASE, AssetId.ETH_BASE)

        assertEquals(
            AssetId.USDC_BASE,
            TipAssetLogic.defaultTipAsset(allThree, AssetId.USDC_BASE) { it == AssetId.USDC_BASE || it == AssetId.KAS }
        )

        assertEquals(
            AssetId.ETH_BASE,
            TipAssetLogic.defaultTipAsset(baseOnly, AssetId.KAS) { it == AssetId.KAS || it == AssetId.ETH_BASE }
        )

        assertEquals(
            AssetId.KAS,
            TipAssetLogic.defaultTipAsset(allThree, AssetId.USDC_BASE) { it == AssetId.KAS }
        )

        assertEquals(
            AssetId.USDC_BASE,
            TipAssetLogic.defaultTipAsset(allThree, AssetId.ETH_BASE) { false }
        )
        assertEquals(
            AssetId.USDC_BASE,
            TipAssetLogic.defaultTipAsset(baseOnly, AssetId.ETH_BASE) { false }
        )
        assertEquals(
            AssetId.KAS,
            TipAssetLogic.defaultTipAsset(setOf(AssetId.KAS), AssetId.USDC_BASE) { false }
        )

        assertNull(TipAssetLogic.defaultTipAsset(emptySet(), AssetId.KAS) { true })
    }

    @Test
    fun defaultSendAssetFollowsFundedThenUsdcWhenBaseEnabledElseKas() {
        val usdcAndEth = BaseWalletSnapshot(
            address = validBase,
            confirmedUsdcUnits = BigInteger.valueOf(2_880_000L),
            confirmedEthWei = BigInteger("3327000000000000")
        )
        val ethOnly = BaseWalletSnapshot(
            address = validBase,
            confirmedUsdcUnits = BigInteger.ZERO,
            confirmedEthWei = BigInteger("3327000000000000")
        )
        val emptyBase = BaseWalletSnapshot(address = validBase)

        assertEquals(
            AssetId.USDC_BASE,
            TipAssetLogic.defaultSendAsset(baseEnabled = true, kasSpendableSompi = 291_000_000L, baseSnapshot = usdcAndEth)
        )
        assertEquals(
            AssetId.KAS,
            TipAssetLogic.defaultSendAsset(baseEnabled = true, kasSpendableSompi = 500_000_000L, baseSnapshot = emptyBase)
        )
        assertEquals(
            AssetId.ETH_BASE,
            TipAssetLogic.defaultSendAsset(baseEnabled = true, kasSpendableSompi = 0L, baseSnapshot = ethOnly)
        )
        assertEquals(
            AssetId.USDC_BASE,
            TipAssetLogic.defaultSendAsset(baseEnabled = true, kasSpendableSompi = 0L, baseSnapshot = emptyBase)
        )
        assertEquals(
            AssetId.KAS,
            TipAssetLogic.defaultSendAsset(baseEnabled = false, kasSpendableSompi = 0L, baseSnapshot = usdcAndEth)
        )
    }

    @Test
    fun senderHasBalanceRequiresEthStrictlyAboveReserve() {
        val usdcQuote = feeQuote(asset = AssetId.USDC_BASE)
        val reserveWei = BaseFeeModel.ethFeeReserveWei(usdcQuote.feeCeilingWei)

        val atReserve = BaseWalletSnapshot(
            address = validBase,
            confirmedEthWei = reserveWei,
            confirmedUsdcUnits = BigInteger.ZERO
        )
        assertFalse(TipAssetLogic.senderHasBalance(AssetId.ETH_BASE, 0L, atReserve, usdcQuote))
        assertFalse(TipAssetLogic.senderHasBalance(AssetId.USDC_BASE, 0L, atReserve, usdcQuote))

        val aboveReserve = BaseWalletSnapshot(
            address = validBase,
            confirmedEthWei = reserveWei.add(BigInteger.ONE),
            confirmedUsdcUnits = BigInteger.ONE
        )
        assertTrue(TipAssetLogic.senderHasBalance(AssetId.ETH_BASE, 0L, aboveReserve, usdcQuote))
        assertTrue(TipAssetLogic.senderHasBalance(AssetId.USDC_BASE, 0L, aboveReserve, usdcQuote))

        val atMinReserve = BaseWalletSnapshot(
            address = validBase,
            confirmedEthWei = BaseConstants.MIN_ETH_RESERVE_WEI
        )
        assertFalse(TipAssetLogic.senderHasBalance(AssetId.ETH_BASE, 0L, atMinReserve, null))
        val aboveMinReserve = BaseWalletSnapshot(
            address = validBase,
            confirmedEthWei = BaseConstants.MIN_ETH_RESERVE_WEI.add(BigInteger.ONE)
        )
        assertTrue(TipAssetLogic.senderHasBalance(AssetId.ETH_BASE, 0L, aboveMinReserve, null))

        assertFalse(TipAssetLogic.senderHasBalance(AssetId.USDC_BASE, 100L, null, usdcQuote))
        assertFalse(TipAssetLogic.senderHasBalance(AssetId.ETH_BASE, 100L, null, usdcQuote))
        assertTrue(TipAssetLogic.senderHasBalance(AssetId.KAS, 1L, null, usdcQuote))
        assertFalse(TipAssetLogic.senderHasBalance(AssetId.KAS, 0L, null, usdcQuote))
    }

    @Test
    fun kasChipsAtSpecPriceRoundTo10_30_200() {
        val chips = TipAssetLogic.tipChips(AssetId.KAS, null, freshPrices(kas = "0.028"), nowMs)
        assertEquals(3, chips.size)
        assertEquals(
            listOf(10L, 30L, 200L).map { BigInteger.valueOf(it * KaspaUnit.SOMPI_PER_KAS) },
            chips.map { it.amount.units }
        )
        assertEquals(listOf("10", "30", "200"), chips.map { it.label })
        assertEquals(listOf("$0.28", "$0.84", "$5.60"), chips.map { it.subLabel })
        assertTrue(chips.none { it.isRemembered })
    }

    @Test
    fun kasChipsAcrossPricesAndNeverZero() {
        val atFiveCents = TipAssetLogic.tipChips(AssetId.KAS, null, freshPrices(kas = "0.05"), nowMs)
        assertEquals(listOf("5", "20", "100"), atFiveCents.map { it.label })

        val atTenCents = TipAssetLogic.tipChips(AssetId.KAS, null, freshPrices(kas = "0.10"), nowMs)
        assertEquals(listOf("3", "10", "50"), atTenCents.map { it.label })

        val atOneDollar = TipAssetLogic.tipChips(AssetId.KAS, null, freshPrices(kas = "1.00"), nowMs)
        assertEquals(listOf("0.3", "1", "5"), atOneDollar.map { it.label })

        val extreme = TipAssetLogic.tipChips(AssetId.KAS, null, freshPrices(kas = "1000000000"), nowMs)
        assertTrue(extreme.isNotEmpty())
        assertTrue(extreme.all { it.amount.isPositive })
    }

    @Test
    fun usdcChipsAreExactDollarsAndRememberedDeduplicates() {
        val baseChips = TipAssetLogic.tipChips(AssetId.USDC_BASE, null, PriceSnapshot(), nowMs)
        assertEquals(listOf(250_000L, 1_000_000L, 5_000_000L).map(BigInteger::valueOf), baseChips.map { it.amount.units })
        assertEquals(listOf("$0.25", "$1", "$5"), baseChips.map { it.label })

        val remembered2 = AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(2_000_000L))
        val withRemembered = TipAssetLogic.tipChips(AssetId.USDC_BASE, remembered2, PriceSnapshot(), nowMs)
        assertEquals(4, withRemembered.size)
        assertTrue(withRemembered[0].isRemembered)
        assertEquals("$2", withRemembered[0].label)
        assertEquals(TipAssetLogic.LAST_TIME_LABEL, withRemembered[0].subLabel)
        assertEquals(listOf("$2", "$0.25", "$1", "$5"), withRemembered.map { it.label })

        val remembered1 = AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(1_000_000L))
        val deduped = TipAssetLogic.tipChips(AssetId.USDC_BASE, remembered1, PriceSnapshot(), nowMs)
        assertEquals(3, deduped.size)
        assertTrue(deduped[0].isRemembered)
        assertEquals(listOf("$1", "$0.25", "$5"), deduped.map { it.label })

        val wrongAsset = AssetAmount(AssetId.KAS, BigInteger.valueOf(100_000_000L))
        val ignored = TipAssetLogic.tipChips(AssetId.USDC_BASE, wrongAsset, PriceSnapshot(), nowMs)
        assertEquals(3, ignored.size)
        assertTrue(ignored.none { it.isRemembered })
    }

    @Test
    fun ethChipsFromFreshPriceRoundDownToSixSigDigitsAndNeverZero() {
        val chips = TipAssetLogic.tipChips(AssetId.ETH_BASE, null, freshPrices(eth = "3000"), nowMs)
        assertEquals(3, chips.size)
        assertEquals(listOf("$0.25", "$1", "$5"), chips.map { it.label })
        assertEquals(
            listOf(
                BigInteger("83333300000000"),
                BigInteger("333333000000000"),
                BigInteger("1666660000000000")
            ),
            chips.map { it.amount.units }
        )
        assertEquals(listOf("0.0000833333", "0.000333333", "0.00166666"), chips.map { it.subLabel })

        assertTrue(chips[0].amount.toBigDecimal().multiply(BigDecimal("3000")) <= BigDecimal("0.25"))
        assertTrue(chips[1].amount.toBigDecimal().multiply(BigDecimal("3000")) <= BigDecimal.ONE)
        assertTrue(chips[2].amount.toBigDecimal().multiply(BigDecimal("3000")) <= BigDecimal("5"))

        val extreme = TipAssetLogic.tipChips(AssetId.ETH_BASE, null, freshPrices(eth = "100000000000000000000"), nowMs)
        assertTrue(extreme.isNotEmpty())
        assertTrue(extreme.all { it.amount.isPositive })
    }

    @Test
    fun staleAndMissingPricesUseFixedChipsWithNoUsdText() {
        for (snap in listOf(PriceSnapshot(), stalePrices())) {
            val kas = TipAssetLogic.tipChips(AssetId.KAS, null, snap, nowMs)
            assertEquals(listOf("10", "30", "200"), kas.map { it.label })
            assertTrue(kas.all { it.subLabel == null && !it.label.contains("$") })

            val eth = TipAssetLogic.tipChips(AssetId.ETH_BASE, null, snap, nowMs)
            assertEquals(
                listOf(
                    BigInteger("100000000000000"),
                    BigInteger("400000000000000"),
                    BigInteger("2000000000000000")
                ),
                eth.map { it.amount.units }
            )
            assertEquals(listOf("0.0001", "0.0004", "0.002"), eth.map { it.label })
            assertTrue(eth.all { !it.label.contains("$") && !(it.subLabel ?: "").contains("$") })
        }
    }

    @Test
    fun validateCustomTipAmountChecksEmptyDecimalsAndBalance() {
        val usdcAvail = AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(10_000_000L))
        assertEquals(
            CustomTipValidation.Invalid(TipAssetLogic.ENTER_AMOUNT_MESSAGE),
            TipAssetLogic.validateCustomTipAmount("", AssetId.USDC_BASE, usdcAvail)
        )
        assertEquals(
            CustomTipValidation.Invalid(TipAssetLogic.ENTER_AMOUNT_MESSAGE),
            TipAssetLogic.validateCustomTipAmount("0.00", AssetId.USDC_BASE, usdcAvail)
        )
        assertEquals(
            CustomTipValidation.Invalid(TipAssetLogic.ENTER_AMOUNT_MESSAGE),
            TipAssetLogic.validateCustomTipAmount("-1", AssetId.USDC_BASE, usdcAvail)
        )
        assertEquals(
            CustomTipValidation.Invalid(TipAssetLogic.TOO_MANY_DECIMALS_MESSAGE),
            TipAssetLogic.validateCustomTipAmount("1.1234567", AssetId.USDC_BASE, usdcAvail)
        )
        assertEquals(
            CustomTipValidation.Invalid(TipAssetLogic.MORE_THAN_YOU_HAVE_MESSAGE),
            TipAssetLogic.validateCustomTipAmount("10.000001", AssetId.USDC_BASE, usdcAvail)
        )
        assertEquals(
            CustomTipValidation.Valid(AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(1_250_000L))),
            TipAssetLogic.validateCustomTipAmount("1,25", AssetId.USDC_BASE, usdcAvail)
        )

        val kasAvail = AssetAmount(AssetId.KAS, BigInteger.valueOf(50L * KaspaUnit.SOMPI_PER_KAS))
        assertEquals(
            CustomTipValidation.Invalid(TipAssetLogic.TOO_MANY_DECIMALS_MESSAGE),
            TipAssetLogic.validateCustomTipAmount("1.123456789", AssetId.KAS, kasAvail)
        )
        assertEquals(
            CustomTipValidation.Valid(AssetAmount(AssetId.KAS, BigInteger.ONE)),
            TipAssetLogic.validateCustomTipAmount("0.00000001", AssetId.KAS, kasAvail)
        )

        val reserve = AssetAmount(AssetId.ETH_BASE, BigInteger("20000000000000"))
        val ethAvail = AssetAmount(AssetId.ETH_BASE, BigInteger("100000000000000"))
        assertEquals(
            CustomTipValidation.Invalid(TipAssetLogic.MORE_THAN_YOU_HAVE_MESSAGE),
            TipAssetLogic.validateCustomTipAmount("0.00009", AssetId.ETH_BASE, ethAvail, reserve)
        )
        assertEquals(
            CustomTipValidation.Valid(AssetAmount(AssetId.ETH_BASE, BigInteger("80000000000000"))),
            TipAssetLogic.validateCustomTipAmount("0.00008", AssetId.ETH_BASE, ethAvail, reserve)
        )
        assertEquals(
            CustomTipValidation.Invalid(TipAssetLogic.TOO_MANY_DECIMALS_MESSAGE),
            TipAssetLogic.validateCustomTipAmount("0.0000000000000000001", AssetId.ETH_BASE, ethAvail, reserve)
        )
    }

    @Test
    fun tipButtonLabelFormatsUsdAndFallbackPerAsset() {
        val fresh = freshPrices(kas = "0.028", eth = "3000")
        val stale = stalePrices(kas = "0.028", eth = "3000")

        assertEquals(
            "Tip $2 in USDC",
            TipAssetLogic.tipButtonLabel(AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(2_000_000L)), stale, nowMs)
        )
        assertEquals(
            "Tip $0.25 in USDC",
            TipAssetLogic.tipButtonLabel(AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(250_000L)), PriceSnapshot(), nowMs)
        )
        assertEquals(
            "Tip $1.50 in USDC",
            TipAssetLogic.tipButtonLabel(AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(1_500_000L)), PriceSnapshot(), nowMs)
        )

        val ethOneDollar = AssetAmount(AssetId.ETH_BASE, BigInteger("333333000000000"))
        assertEquals("Tip $1 in ETH", TipAssetLogic.tipButtonLabel(ethOneDollar, fresh, nowMs))
        val ethFixed = AssetAmount(AssetId.ETH_BASE, BigInteger("400000000000000"))
        assertEquals("Tip 0.0004 ETH", TipAssetLogic.tipButtonLabel(ethFixed, stale, nowMs))

        val kas30 = AssetAmount(AssetId.KAS, BigInteger.valueOf(30L * KaspaUnit.SOMPI_PER_KAS))
        assertEquals("Tip $0.84 in KAS", TipAssetLogic.tipButtonLabel(kas30, fresh, nowMs))
        assertEquals("Tip 30 \$KAS", TipAssetLogic.tipButtonLabel(kas30, stale, nowMs))
        assertEquals("Send $0.84 in KAS", BaseChatPayLogic.sendButtonLabel(kas30, fresh, nowMs))
        assertEquals("Send 30 \$KAS", BaseChatPayLogic.sendButtonLabel(kas30, stale, nowMs))
    }

    @Test
    fun networkFeeTextRespectsEthFreshnessAndAddFundsVisibility() {
        val quote = feeQuote(asset = AssetId.USDC_BASE, l1Wei = 3_000_000_000_000L)
        val evalFresh = BaseSendModel.evaluate(
            asset = AssetId.USDC_BASE,
            amountInput = BaseSendAmountInput.Exact(AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(1_000_000L))),
            ethBalance = AssetAmount(AssetId.ETH_BASE, BigInteger("10000000000000000")),
            usdcBalance = AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(5_000_000L)),
            feeQuote = quote,
            prices = freshPrices(eth = "3000"),
            sendKind = BaseSendKind.TIP,
            nowMs = nowMs
        )
        val freshText = TipAssetLogic.baseNetworkFeeText(evalFresh, freshPrices(eth = "3000"), nowMs, feeQuoteFailed = false)
        assertEquals("about $0.01 in ETH", freshText)

        val subCentQuote = feeQuote(asset = AssetId.USDC_BASE, l1Wei = 500_000_000_000L)
        val evalSubCent = BaseSendModel.evaluate(
            asset = AssetId.USDC_BASE,
            amountInput = BaseSendAmountInput.Exact(AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(1_000_000L))),
            ethBalance = AssetAmount(AssetId.ETH_BASE, BigInteger("10000000000000000")),
            usdcBalance = AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(5_000_000L)),
            feeQuote = subCentQuote,
            prices = freshPrices(eth = "3000"),
            sendKind = BaseSendKind.TIP,
            nowMs = nowMs
        )
        assertEquals(
            "<$0.01 in ETH",
            TipAssetLogic.baseNetworkFeeText(evalSubCent, freshPrices(eth = "3000"), nowMs, feeQuoteFailed = false)
        )

        val staleText = TipAssetLogic.baseNetworkFeeText(evalFresh, stalePrices(eth = "3000"), nowMs, feeQuoteFailed = false)
        assertFalse("Stale price must hide USD: $staleText", staleText.contains("$"))
        assertTrue(staleText.startsWith("about ") && staleText.endsWith(" ETH"))

        assertEquals("Unavailable", TipAssetLogic.baseNetworkFeeText(null, PriceSnapshot(), nowMs, feeQuoteFailed = true))
        assertEquals("Checking\u2026", TipAssetLogic.baseNetworkFeeText(null, PriceSnapshot(), nowMs, feeQuoteFailed = false))

        assertTrue(TipAssetLogic.shouldShowAddFunds(BaseSendBlockReason.INSUFFICIENT_BALANCE))
        assertTrue(TipAssetLogic.shouldShowAddFunds(BaseSendBlockReason.INSUFFICIENT_ETH_FOR_FEE))
        assertFalse(TipAssetLogic.shouldShowAddFunds(BaseSendBlockReason.FEES_TOO_HIGH))
        assertFalse(TipAssetLogic.shouldShowAddFunds(BaseSendBlockReason.NO_FEE_QUOTE))
        assertFalse(TipAssetLogic.shouldShowAddFunds(BaseSendBlockReason.AMOUNT_TOO_SMALL))
        assertFalse(TipAssetLogic.shouldShowAddFunds(null))
    }

    @Test
    fun baseOutcomeDecisionPublishesOnlyOnConfirmedOrPendingAndSavesNonFailed() {
        val confirmed = TipAssetLogic.decideBaseTipOutcome(
            BaseSendOutcome.Confirmed(dummyBaseRecord(status = BasePaymentStatus.CONFIRMED))
        )
        assertTrue(confirmed.publishReceipt)
        assertTrue(confirmed.saveRemembered)
        assertTrue(confirmed.closeSheet)
        assertEquals(TipAssetLogic.TIP_SENT_TOAST, confirmed.toastMessage)
        assertNull(confirmed.inlineError)

        val pending = TipAssetLogic.decideBaseTipOutcome(
            BaseSendOutcome.Pending(dummyBaseRecord(status = BasePaymentStatus.PENDING))
        )
        assertTrue(pending.publishReceipt)
        assertTrue(pending.saveRemembered)
        assertTrue(pending.closeSheet)
        assertEquals(TipAssetLogic.TIP_PENDING_TOAST, pending.toastMessage)
        assertNull(pending.inlineError)

        val checking = TipAssetLogic.decideBaseTipOutcome(
            BaseSendOutcome.Checking(
                record = dummyBaseRecord(status = BasePaymentStatus.SUBMITTING),
                message = BaseWalletEngine.SENDING_CHECKING_MESSAGE
            )
        )
        assertFalse(checking.publishReceipt)
        assertTrue(checking.saveRemembered)
        assertTrue(checking.closeSheet)
        assertEquals(BaseWalletEngine.SENDING_CHECKING_MESSAGE, checking.toastMessage)
        assertNull(checking.inlineError)

        val failed = TipAssetLogic.decideBaseTipOutcome(
            BaseSendOutcome.Failed(
                reason = BaseSendFailureReason.FEES_TOO_HIGH,
                message = ""
            )
        )
        assertFalse(failed.publishReceipt)
        assertFalse(failed.saveRemembered)
        assertFalse(failed.closeSheet)
        assertNull(failed.toastMessage)
        assertEquals(BaseConstants.FEES_TOO_HIGH_MESSAGE, failed.inlineError)
    }

    @Test
    fun kasOutcomeSavesRememberedOnlyWhenNonFailed() {
        assertTrue(TipAssetLogic.shouldSaveRememberedKasTip(SendOutcome.Sent(dummyKasRecord())))
        assertTrue(TipAssetLogic.shouldSaveRememberedKasTip(SendOutcome.QueuedOffline(dummyKasRecord(PaymentStatus.SIGNED_OFFLINE))))
        assertTrue(
            TipAssetLogic.shouldSaveRememberedKasTip(
                SendOutcome.OutcomeUnknown(dummyKasRecord(PaymentStatus.OUTCOME_UNKNOWN), IllegalStateException("timeout"))
            )
        )
        assertFalse(TipAssetLogic.shouldSaveRememberedKasTip(SendOutcome.Failed("Network error")))
    }

    @Test
    fun profileTipReceiptOmitsETagWhilePostTipIncludesIt() {
        val (senderPriv, senderPub) = NostrKeyCrypto.generateKeyPair()
        val (_, recipientPub) = NostrKeyCrypto.generateKeyPair()
        val basePriv = hexToBytes(syntheticBasePrivHex)

        val profileReceipt = BaseTipReceipt.buildEvent(
            recipientPubkey = recipientPub,
            postId = null,
            asset = AssetId.USDC_BASE,
            txId = syntheticTxHash,
            baseAddress = validBase,
            amountUnits = BigInteger.valueOf(2_000_000L),
            senderNostrPubkeyHex = senderPub,
            senderNostrPrivateKeyHex = senderPriv,
            basePrivateKey = basePriv,
            createdAt = 1_750_000_000
        )
        assertEquals(NostrKind.BASE_TIP_RECEIPT, profileReceipt.kind)
        assertTrue(profileReceipt.isValidSignature())
        assertTrue("Profile tip receipt must omit 'e' tag", profileReceipt.tags.none { it.firstOrNull() == "e" })
        val parsedProfile = BaseTipReceipt.parse(profileReceipt)
        assertNotNull(parsedProfile)
        assertNull(parsedProfile!!.postId)
        assertEquals(AssetId.USDC_BASE, parsedProfile.asset)
        assertEquals(BigInteger.valueOf(2_000_000L), parsedProfile.amountUnits)

        val postReceipt = BaseTipReceipt.buildEvent(
            recipientPubkey = recipientPub,
            postId = syntheticPostId,
            asset = AssetId.ETH_BASE,
            txId = syntheticTxHash,
            baseAddress = validBase,
            amountUnits = BigInteger("333333000000000"),
            senderNostrPubkeyHex = senderPub,
            senderNostrPrivateKeyHex = senderPriv,
            basePrivateKey = basePriv,
            createdAt = 1_750_000_000
        )
        assertEquals(NostrKind.BASE_TIP_RECEIPT, postReceipt.kind)
        assertTrue(postReceipt.isValidSignature())
        assertEquals(listOf("e", syntheticPostId), postReceipt.tags.firstOrNull { it.firstOrNull() == "e" })
        val parsedPost = BaseTipReceipt.parse(postReceipt)
        assertNotNull(parsedPost)
        assertEquals(syntheticPostId, parsedPost!!.postId)
        assertEquals(AssetId.ETH_BASE, parsedPost.asset)
    }

    private fun hexToBytes(hex: String): ByteArray {
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            out[i] = hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return out
    }
}
