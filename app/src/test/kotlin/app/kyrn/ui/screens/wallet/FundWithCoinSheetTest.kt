package app.kyrn.ui.screens.wallet

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.content.res.Resources
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.sp
import androidx.test.core.app.ApplicationProvider
import app.kyrn.R
import app.kyrn.shell.AppType
import app.kyrn.shell.DarkAppColors
import app.kyrn.shell.LightAppColors
import app.kyrn.shell.LocalAppColors
import app.kyrn.shell.LocalAppType
import app.kyrn.swap.SwapAsset
import app.kyrn.swap.SwapProvider
import app.kyrn.swap.SwapQuote
import app.kyrn.swap.SwapStatus
import app.kyrn.swap.SwapTrade
import app.kyrn.ui.kit.SheetHost
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class FundWithCoinSheetTest {
    val rule = createComposeRule()

    private val registerHostActivity = object : ExternalResource() {
        override fun before() {
            val app = ApplicationProvider.getApplicationContext<Application>()
            shadowOf(app.packageManager).addOrUpdateActivity(
                ActivityInfo().apply {
                    name = ComponentActivity::class.java.name
                    packageName = app.packageName
                }
            )
        }
    }

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(registerHostActivity).around(rule)

    private val stringMap = mapOf(
        R.string.p5_swap_title to "Fund with another coin",
        R.string.p5_swap_receive_label to "Receive",
        R.string.p5_swap_from_label to "Send from",
        R.string.p5_swap_amount_label to "Amount",
        R.string.p5_swap_refund_label to "Refund %1\$s address",
        R.string.p5_swap_refund_optional_label to "Refund address (optional)",
        R.string.p5_swap_get_quote to "Get quote",
        R.string.p5_swap_create_deposit to "Create deposit address",
        R.string.p5_swap_disclosure to "Non-custodial deposit quote.",
        R.string.p5_swap_recent_title to "Recent swaps",
        R.string.p5_swap_status_waiting to "Waiting for deposit",
        R.string.p5_swap_status_swapping to "Swapping",
        R.string.p5_swap_status_done to "Done",
        R.string.p5_swap_status_expired to "Expired",
        R.string.p5_swap_status_refunded to "Refunded",
        R.string.p5_swap_status_failed to "Failed",
        R.string.p5_swap_hint_waiting to "Send the exact amount above before the quote expires.",
        R.string.p5_swap_hint_swapping to "Deposit detected. Sending to your Kyrn wallet…",
        R.string.p5_swap_hint_done to "Funds sent to your Kyrn wallet.",
        R.string.p5_swap_hint_expired to "Deposit window expired before funds arrived.",
        R.string.p5_swap_hint_refunded to "Provider refunded this swap to your refund address.",
        R.string.p5_swap_hint_failed to "Swap did not complete. Use Copy ID if you need provider support.",
        R.string.l2_receive_copy to "Copy address"
    )

    @Suppress("DEPRECATION")
    private class FakeStringResources(
        base: Resources,
        private val strings: Map<Int, String>
    ) : Resources(base.assets, base.displayMetrics, base.configuration) {
        override fun getText(id: Int): CharSequence = strings[id] ?: "res_$id"
        override fun getString(id: Int): String = strings[id] ?: "res_$id"
        override fun getString(id: Int, vararg formatArgs: Any?): String {
            val raw = strings[id] ?: return "res_$id"
            return String.format(raw, *formatArgs)
        }
    }

    private fun testType(): AppType {
        val base = TextStyle(fontFamily = FontFamily.Default, fontSize = 14.sp)
        return AppType(
            display = base,
            headline = base,
            title1 = base,
            title2 = base,
            title3 = base,
            name = base,
            menuItem = base,
            button = base,
            body = base,
            bodyMedium = base,
            bodySemi = base,
            bodyBold = base,
            small = base,
            smallMedium = base,
            smallSemi = base,
            smallBold = base,
            caption = base,
            captionSemi = base,
            micro = base,
            microMedium = base,
            microBold = base,
            badge = base
        )
    }

    @Composable
    private fun TestSheetEnv(dark: Boolean, content: @Composable BoxScope.() -> Unit) {
        val baseContext = LocalContext.current
        val fakeRes = FakeStringResources(baseContext.resources, stringMap)
        val fakeContext: Context = object : ContextWrapper(baseContext) {
            override fun getResources(): Resources = fakeRes
        }
        CompositionLocalProvider(
            LocalContext provides fakeContext,
            LocalResources provides fakeRes,
            LocalAppColors provides if (dark) DarkAppColors else LightAppColors,
            LocalAppType provides testType()
        ) {
            MaterialTheme {
                Box(Modifier.fillMaxSize()) {
                    content()
                }
            }
        }
    }

    @Test
    fun fundWithCoinSheetRendersInsideScrollableSheetHostWithoutCrash() {
        val quote = SwapQuote(
            provider = SwapProvider.NEAR_INTENTS,
            providerLabel = "NEAR Intents",
            sourceAsset = SwapAsset.BTC,
            destAsset = SwapAsset.USDC_BASE,
            sendAmount = "0.002",
            expectedReceiveAmount = "180.50",
            estimatedSeconds = 35
        )
        val recent = SwapTrade(
            tradeId = "trade-1",
            ownerPubkey = "a".repeat(64),
            provider = SwapProvider.NEAR_INTENTS,
            providerLabel = "NEAR Intents",
            sourceAsset = SwapAsset.SOL,
            destAsset = SwapAsset.USDC_BASE,
            sendAmount = "1.0",
            expectedReceiveAmount = "150.00",
            depositAddress = "So11111111111111111111111111111111111111112",
            destinationAddress = "0x1111111111111111111111111111111111111111",
            status = SwapStatus.WAITING,
            createdAtMs = 1_700_000_000_000L
        )
        rule.setContent {
            TestSheetEnv(dark = true) {
                SheetHost(
                    visible = true,
                    onDismiss = {},
                    scrimDescription = "Close"
                ) {
                    FundWithCoinSheet(
                        state = FundWithCoinUiState(
                            destAsset = SwapAsset.USDC_BASE,
                            destOptions = listOf(SwapAsset.USDC_BASE, SwapAsset.ETH_BASE),
                            sourceAsset = SwapAsset.BTC,
                            sourceOptions = listOf(SwapAsset.BTC, SwapAsset.SOL, SwapAsset.ETH),
                            amountInput = "0.002",
                            refundAddressInput = "",
                            refundRequired = true,
                            quote = quote,
                            recentTrades = listOf(recent)
                        ),
                        on = FundWithCoinActions()
                    )
                }
            }
        }
        rule.onNodeWithText("Fund with another coin").assertIsDisplayed()
        rule.onNodeWithText("Create deposit address").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun activeTradeCardRendersInsideScrollableSheetHostWithoutCrash() {
        val active = SwapTrade(
            tradeId = "trade-active-1",
            ownerPubkey = "a".repeat(64),
            provider = SwapProvider.NEAR_INTENTS,
            providerLabel = "NEAR Intents",
            sourceAsset = SwapAsset.ZEC,
            destAsset = SwapAsset.USDC_BASE,
            sendAmount = "0.1",
            expectedReceiveAmount = "81.35",
            depositAddress = "t1Hsc1LR8yKnbbe3twRp88p6vFfC5t7DLbs",
            destinationAddress = "0x1111111111111111111111111111111111111111",
            status = SwapStatus.SWAPPING,
            createdAtMs = 1_700_000_000_000L
        )
        rule.setContent {
            TestSheetEnv(dark = false) {
                SheetHost(
                    visible = true,
                    onDismiss = {},
                    scrimDescription = "Close"
                ) {
                    FundWithCoinSheet(
                        state = FundWithCoinUiState(
                            destAsset = SwapAsset.USDC_BASE,
                            destOptions = listOf(SwapAsset.USDC_BASE, SwapAsset.ETH_BASE),
                            sourceAsset = SwapAsset.ZEC,
                            sourceOptions = listOf(SwapAsset.BTC, SwapAsset.SOL, SwapAsset.ZEC, SwapAsset.DOGE),
                            amountInput = "0.1",
                            refundAddressInput = "",
                            refundRequired = true,
                            activeTrade = active
                        ),
                        on = FundWithCoinActions()
                    )
                }
            }
        }
        rule.onNodeWithText("Fund with another coin").assertIsDisplayed()
        rule.onNodeWithText(active.depositAddress).assertIsDisplayed()
    }

    @Test
    fun terminalTradeHidesDepositAddressAndShowsNewSwapAction() {
        val done = SwapTrade(
            tradeId = "trade-done-1",
            ownerPubkey = "a".repeat(64),
            provider = SwapProvider.NEAR_INTENTS,
            providerLabel = "NEAR Intents",
            sourceAsset = SwapAsset.SOL,
            destAsset = SwapAsset.USDC_BASE,
            sendAmount = "0.05",
            expectedReceiveAmount = "3.03",
            depositAddress = "HzYUbJzGr27j1ZAZ7HfyHb9tZbWVpNxyzgPFEUiJG33d",
            destinationAddress = "0x1111111111111111111111111111111111111111",
            status = SwapStatus.DONE,
            createdAtMs = 1_700_000_000_000L
        )
        rule.setContent {
            TestSheetEnv(dark = true) {
                SheetHost(
                    visible = true,
                    onDismiss = {},
                    scrimDescription = "Close"
                ) {
                    FundWithCoinSheet(
                        state = FundWithCoinUiState(
                            destAsset = SwapAsset.USDC_BASE,
                            destOptions = listOf(SwapAsset.USDC_BASE, SwapAsset.ETH_BASE),
                            sourceAsset = SwapAsset.SOL,
                            sourceOptions = listOf(SwapAsset.SOL, SwapAsset.BTC),
                            amountInput = "0.05",
                            refundAddressInput = "",
                            refundRequired = true,
                            activeTrade = done
                        ),
                        on = FundWithCoinActions()
                    )
                }
            }
        }
        rule.onNodeWithText("Funds sent to your Kyrn wallet.").assertIsDisplayed()
        rule.onNodeWithText("New swap").assertIsDisplayed()
        rule.onNodeWithText(done.depositAddress).assertDoesNotExist()
    }

    @Test
    fun fundWithCoinSheetDoesNotNestVerticalScrollInsideAppBottomSheet() {
        val src = File("src/main/java/app/kyrn/ui/screens/wallet/FundWithCoinSheet.kt")
        assertTrue("missing ${src.path}", src.exists())
        val text = src.readText()
        assertFalse(
            "FundWithCoinSheet runs inside scrollable AppBottomSheet and must not add nested verticalScroll",
            text.contains("verticalScroll(")
        )
    }
}
