package app.kyrn.shell

import app.kyrn.nostr.DmRecipientKind
import app.kyrn.wallet.AssetAmount
import app.kyrn.wallet.AssetId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.math.BigInteger

class PaymentNoticeLogicTest {
    private val kasTx = "a".repeat(64)
    private val baseTx = "0x" + "b".repeat(64)
    private val kasLink = "https://explorer.kaspa.org/txs/$kasTx"
    private val baseLink = "https://basescan.org/tx/$baseTx"

    private val pool = listOf("wss://relay.one.example", "wss://relay.two.example")
    private val inbox = listOf(
        "wss://inbox.a.example/",
        "WSS://Inbox.B.example",
        "wss://inbox.c.example",
        "wss://inbox.d.example"
    )
    private val appTags = listOf(listOf("kaspa_tx", kasTx), listOf("kaspa_amount", "200000000"))

    private fun usdc(units: Long) = AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(units))
    private fun eth(wei: String) = AssetAmount(AssetId.ETH_BASE, BigInteger(wei))

    @Test
    fun kaspaWholeAmount() {
        assertEquals("Sent you 2 KAS: $kasLink", PaymentNoticeLogic.kaspaLine(200_000_000L, kasTx))
    }

    @Test
    fun kaspaFractionalAmountIsExact() {
        assertEquals("Sent you 1.5 KAS: $kasLink", PaymentNoticeLogic.kaspaLine(150_000_000L, kasTx))
        assertEquals("Sent you 0.00000001 KAS: $kasLink", PaymentNoticeLogic.kaspaLine(1L, kasTx))
    }

    @Test
    fun kaspaTipSaysTipped() {
        assertEquals("Tipped you 2 KAS: $kasLink", PaymentNoticeLogic.kaspaLine(200_000_000L, kasTx, isTip = true))
    }

    @Test
    fun kaspaTxIdIsNormalised() {
        assertEquals("Sent you 2 KAS: $kasLink", PaymentNoticeLogic.kaspaLine(200_000_000L, " ${kasTx.uppercase()} "))
    }

    @Test
    fun kaspaRejectsBadInput() {
        assertNull(PaymentNoticeLogic.kaspaLine(0L, kasTx))
        assertNull(PaymentNoticeLogic.kaspaLine(-1L, kasTx))
        assertNull(PaymentNoticeLogic.kaspaLine(Long.MIN_VALUE, kasTx))
        assertNull(PaymentNoticeLogic.kaspaLine(200_000_000L, ""))
        assertNull(PaymentNoticeLogic.kaspaLine(200_000_000L, "a".repeat(63)))
        assertNull(PaymentNoticeLogic.kaspaLine(200_000_000L, "g".repeat(64)))
        assertNull(PaymentNoticeLogic.kaspaLine(200_000_000L, "$kasTx\nhttps://evil.example"))
    }

    @Test
    fun usdcKeepsTwoDecimals() {
        assertEquals("Sent you 5.00 USDC on Base: $baseLink", PaymentNoticeLogic.baseLine(usdc(5_000_000L), baseTx))
        assertEquals("Sent you 1.50 USDC on Base: $baseLink", PaymentNoticeLogic.baseLine(usdc(1_500_000L), baseTx))
        assertEquals("Sent you 0.000001 USDC on Base: $baseLink", PaymentNoticeLogic.baseLine(usdc(1L), baseTx))
    }

    @Test
    fun ethIsWrittenAsEthAmount() {
        assertEquals(
            "Sent you 0.00033 ETH on Base: $baseLink",
            PaymentNoticeLogic.baseLine(eth("330000000000000"), baseTx)
        )
        assertEquals("Sent you 1 ETH on Base: $baseLink", PaymentNoticeLogic.baseLine(eth("1000000000000000000"), baseTx))
        assertEquals(
            "Sent you 0.000000000000000001 ETH on Base: $baseLink",
            PaymentNoticeLogic.baseLine(eth("1"), baseTx)
        )
    }

    @Test
    fun baseTipSaysTipped() {
        assertEquals(
            "Tipped you 5.00 USDC on Base: $baseLink",
            PaymentNoticeLogic.baseLine(usdc(5_000_000L), baseTx, isTip = true)
        )
    }

    @Test
    fun baseHashIsLowercased() {
        val upper = "0x" + "B".repeat(64)
        assertEquals("Sent you 5.00 USDC on Base: $baseLink", PaymentNoticeLogic.baseLine(usdc(5_000_000L), upper))
    }

    @Test
    fun baseRejectsBadInput() {
        assertNull(PaymentNoticeLogic.baseLine(usdc(0L), baseTx))
        assertNull(PaymentNoticeLogic.baseLine(AssetAmount(AssetId.KAS, BigInteger.ONE), baseTx))
        assertNull(PaymentNoticeLogic.baseLine(usdc(5_000_000L), "b".repeat(64)))
        assertNull(PaymentNoticeLogic.baseLine(usdc(5_000_000L), "0x" + "b".repeat(63)))
        assertNull(PaymentNoticeLogic.baseLine(usdc(5_000_000L), "$baseTx "))
        assertNull(PaymentNoticeLogic.baseLine(AssetId.KAS, BigInteger.ONE, baseTx))
        assertNull(PaymentNoticeLogic.baseLine(AssetId.USDC_BASE, BigInteger.valueOf(-1L), baseTx))
    }

    @Test
    fun baseOverloadMatches() {
        assertEquals(
            PaymentNoticeLogic.baseLine(usdc(2_500_000L), baseTx),
            PaymentNoticeLogic.baseLine(AssetId.USDC_BASE, BigInteger.valueOf(2_500_000L), baseTx)
        )
    }

    @Test
    fun nip17GetsPlainLineNoTagsInboxPlusPool() {
        var appCalled = false
        val plan = PaymentNoticeLogic.plan(
            kind = DmRecipientKind.NIP17,
            inboxRelays = inbox,
            pool = pool,
            plainLine = { PaymentNoticeLogic.kaspaLine(200_000_000L, kasTx) },
            appNotice = { appCalled = true; "Sent 2 \$KAS" to appTags }
        )!!
        assertFalse("no payment proof for a plain notice", appCalled)
        assertEquals("Sent you 2 KAS: $kasLink", plan.content)
        assertTrue(plan.tags.isEmpty())
        assertFalse(plan.content.startsWith("bitchat1:"))
        assertEquals(
            listOf(
                "wss://inbox.a.example",
                "wss://inbox.b.example",
                "wss://inbox.c.example",
                "wss://relay.one.example",
                "wss://relay.two.example"
            ),
            plan.targets
        )
    }

    @Test
    fun nip17InboxOverlappingPoolIsNotDuplicated() {
        val plan = PaymentNoticeLogic.plan(
            kind = DmRecipientKind.NIP17,
            inboxRelays = listOf("wss://relay.one.example/", "ws://plain.example", "wss://127.0.0.1"),
            pool = pool,
            plainLine = { "line" },
            appNotice = { fail("app notice built for NIP17"); null }
        )!!
        assertEquals(pool, plan.targets)
    }

    @Test
    fun nip17WithoutUsableLineSendsNothing() {
        var appCalled = false
        val plan = PaymentNoticeLogic.plan(
            kind = DmRecipientKind.NIP17,
            inboxRelays = inbox,
            pool = pool,
            plainLine = { null },
            appNotice = { appCalled = true; "x" to appTags }
        )
        assertNull(plan)
        assertFalse(appCalled)
    }

    @Test
    fun appAndUnknownKindsKeepTodaysNotice() {
        for (kind in listOf(DmRecipientKind.APP_CLASSIC, DmRecipientKind.APP_PQ, DmRecipientKind.UNKNOWN)) {
            var plainCalled = false
            val plan = PaymentNoticeLogic.plan(
                kind = kind,
                inboxRelays = inbox,
                pool = pool,
                plainLine = { plainCalled = true; "plain" },
                appNotice = { "Sent 2 \$KAS" to appTags }
            )!!
            assertFalse("$kind", plainCalled)
            assertEquals("$kind", "Sent 2 \$KAS", plan.content)
            assertEquals("$kind", appTags, plan.tags)
            assertNull("$kind: default send to our pool", plan.targets)
        }
    }

    @Test
    fun appNoticeFailureSendsNothing() {
        val plan = PaymentNoticeLogic.plan(
            kind = DmRecipientKind.APP_CLASSIC,
            inboxRelays = emptyList(),
            pool = pool,
            plainLine = { "plain" },
            appNotice = { null }
        )
        assertNull(plan)
    }

    @Test
    fun onlyNip17IsPlain() {
        assertTrue(PaymentNoticeLogic.isPlain(DmRecipientKind.NIP17))
        for (kind in DmRecipientKind.values().filter { it != DmRecipientKind.NIP17 }) {
            assertFalse("$kind", PaymentNoticeLogic.isPlain(kind))
        }
    }
}
