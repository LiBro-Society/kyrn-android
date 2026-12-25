package app.kyrn.feed

import app.kyrn.nostr.NostrKind
import app.kyrn.wallet.AssetAmount
import app.kyrn.wallet.AssetId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger

class BaseTipAlertsTest {
    private val templates = AlertTemplates(
        liked = "%1\$s liked",
        likedOthers = "%1\$s and %2\$d",
        reposted = "%1\$s reposted",
        repostedOthers = "%1\$s and %2\$d",
        replied = "%1\$s replied",
        mentioned = "%1\$s mentioned",
        tipped = "%1\$s tipped you %2\$s \$KAS",
        tippedUnsigned = "Tip · %1\$s \$KAS"
    )

    private val signedActor = "aa".repeat(32)

    private fun alert(kind: Int, text: String, actor: String = signedActor) = FeedDatabase.FeedAlert(
        id = "e1",
        actorPubkey = actor,
        kind = kind,
        targetPostId = null,
        text = text,
        createdAt = 1_000
    )

    @Test
    fun kindOfBaseAndKasTipReceiptsAreTips() {
        assertEquals(AlertGroupKind.TIP, AlertsLogic.kindOf(alert(NostrKind.BASE_TIP_RECEIPT, "Tipped you 5.00 USDC")))
        assertEquals(AlertGroupKind.TIP, AlertsLogic.kindOf(alert(NostrKind.KASPA_TIP_RECEIPT, "Tipped you 5 KAS")))
    }

    @Test
    fun baseTipAlertTextFormatsUsdc() {
        val amount = AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(5_000_000L))
        assertEquals("Tipped you 5.00 USDC", AlertsLogic.baseTipAlertText(amount))
    }

    @Test
    fun baseTipAlertTextFormatsEth() {
        val amount = AssetAmount(AssetId.ETH_BASE, BigInteger.valueOf(400_000_000_000_000L))
        assertEquals("Tipped you 0.0004 ETH", AlertsLogic.baseTipAlertText(amount))
    }

    @Test
    fun baseTipAlertTextIsNullForKas() {
        val amount = AssetAmount(AssetId.KAS, BigInteger.valueOf(500_000_000L))
        assertNull(AlertsLogic.baseTipAlertText(amount))
    }

    @Test
    fun signedBaseUsdcTipGroupsAndSaysTippedYouWithCoin() {
        val groups = AlertsLogic.group(listOf(alert(NostrKind.BASE_TIP_RECEIPT, "Tipped you 5.00 USDC")), seenAt = 0L)
        assertEquals(1, groups.size)
        val g = groups.single()
        assertEquals(AlertGroupKind.TIP, g.kind)
        assertEquals("5.00 USDC", g.amountText)
        assertTrue(g.baseTip)
        assertEquals("Jon tipped you 5.00 USDC", AlertsLogic.sentence(g, "Jon", templates))
    }

    @Test
    fun unsignedBaseUsdcTipUsesNeutralTemplate() {
        val groups = AlertsLogic.group(
            listOf(alert(NostrKind.BASE_TIP_RECEIPT, "Tipped you 5.00 USDC", actor = "")),
            seenAt = 0L
        )
        val g = groups.single()
        assertEquals("Tip · 5.00 USDC", AlertsLogic.sentence(g, "", templates))
    }

    @Test
    fun ethBaseTipSaysTippedYouWithEthCoin() {
        val groups = AlertsLogic.group(listOf(alert(NostrKind.BASE_TIP_RECEIPT, "Tipped you 0.0004 ETH")), seenAt = 0L)
        val g = groups.single()
        assertEquals("0.0004 ETH", g.amountText)
        assertEquals("Jon tipped you 0.0004 ETH", AlertsLogic.sentence(g, "Jon", templates))
    }

    @Test
    fun kasTipAlertIsUnchangedSignedAndUnsigned() {
        val signed = AlertsLogic.group(listOf(alert(NostrKind.KASPA_TIP_RECEIPT, "Tipped you 5 KAS")), seenAt = 0L).single()
        assertEquals("5", signed.amountText)
        assertFalse(signed.baseTip)
        assertEquals("Jon tipped you 5 \$KAS", AlertsLogic.sentence(signed, "Jon", templates))

        val unsigned = AlertsLogic.group(
            listOf(alert(NostrKind.KASPA_TIP_RECEIPT, "Tipped you 5 KAS", actor = "")),
            seenAt = 0L
        ).single()
        assertEquals("Tip · 5 \$KAS", AlertsLogic.sentence(unsigned, "", templates))
    }

    @Test
    fun amountNeverShowsWithWrongCoin() {
        val kasWithUsdcText = AlertsLogic.group(
            listOf(alert(NostrKind.KASPA_TIP_RECEIPT, "Tipped you 5.00 USDC")),
            seenAt = 0L
        ).single()
        assertFalse(kasWithUsdcText.baseTip)
        assertNull(kasWithUsdcText.amountText)

        val baseWithKasText = AlertsLogic.group(
            listOf(alert(NostrKind.BASE_TIP_RECEIPT, "Tipped you 5 KAS")),
            seenAt = 0L
        ).single()
        assertTrue(baseWithKasText.baseTip)
        assertNull(baseWithKasText.amountText)
    }

    @Test
    fun amountParsersRejectTrailingTextAndCrossCoinText() {
        assertNull(AlertsLogic.baseTipAmount("Tipped you 5.00 USDC extra"))
        assertNull(AlertsLogic.tipAmount("Tipped you 5.00 USDC"))
    }
}
