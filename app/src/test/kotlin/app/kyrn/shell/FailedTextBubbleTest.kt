package app.kyrn.shell

import android.app.Application
import android.content.pm.ActivityInfo
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import app.kyrn.ui.screens.chat.DeliveryStatus as UiStatus
import app.kyrn.ui.screens.chat.FailedSendRetryLine
import org.junit.Assert.assertEquals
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
class FailedTextBubbleTest {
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

    @Test
    fun outgoingFailedTextSetsTransferFailedOnBubble() {
        val msg = DmMessage(
            id = "text-fail-1",
            timeMs = 1_000L,
            fromMe = true,
            text = "hello",
            route = DmRoute.NOSTR,
            delivered = false,
            localImagePath = null,
            transferFailed = true
        )
        val bubble = buildChatBubbleItem(
            m = msg,
            isRequest = false,
            photoLabel = "Photo",
            isAllowedLocalImage = { false },
            status = UiStatus.WAITING
        )
        assertTrue(bubble.mine)
        assertEquals("hello", bubble.text)
        assertTrue(bubble.transferFailed)
    }

    @Test
    fun incomingOrNonFailedTextDoesNotSetTransferFailed() {
        val incoming = DmMessage(
            id = "text-in-1",
            timeMs = 1_000L,
            fromMe = false,
            text = "hi",
            route = DmRoute.NOSTR,
            localImagePath = null,
            transferFailed = true
        )
        val outgoingOk = DmMessage(
            id = "text-ok-1",
            timeMs = 1_000L,
            fromMe = true,
            text = "hi",
            route = DmRoute.NOSTR,
            localImagePath = null,
            transferFailed = false
        )
        assertFalse(buildChatBubbleItem(incoming, false, "Photo", { false }, null).transferFailed)
        assertFalse(buildChatBubbleItem(outgoingOk, false, "Photo", { false }, UiStatus.WAITING).transferFailed)
    }

    @Test
    fun failedTextBubbleRetryLineRendersAndInvokesCallbackOnTap() {
        val bubble = buildChatBubbleItem(
            m = DmMessage(
                id = "retry-msg-42",
                timeMs = 1_000L,
                fromMe = true,
                text = "hello",
                route = DmRoute.NOSTR,
                localImagePath = null,
                transferFailed = true
            ),
            isRequest = false,
            photoLabel = "Photo",
            isAllowedLocalImage = { false },
            status = UiStatus.WAITING
        )
        assertTrue(bubble.transferFailed)

        val retried = mutableListOf<String>()
        val retryLabel = "Couldn't send · Tap to retry"
        rule.setContent {
            if (bubble.transferFailed) {
                FailedSendRetryLine(label = retryLabel, onClick = { retried.add(bubble.id) })
            }
        }
        rule.onNodeWithText(retryLabel).assertIsDisplayed()
        rule.onNodeWithText(retryLabel).performClick()
        assertEquals(listOf("retry-msg-42"), retried)
    }

    @Test
    fun mergedConversationAliasesIncludePrivateChatMapKeyForRetry() {
        val peerHex = "b".repeat(64)
        val nostrAlias = "nostr_${peerHex.take(16)}"
        val merged = InboxLogic.merge(
            listOf(
                DmConversationInput(
                    key = nostrAlias,
                    accountPubkey = peerHex,
                    noiseFingerprint = null,
                    nickname = "Bob",
                    aliases = setOf(nostrAlias),
                    messages = listOf(
                        DmMessage(
                            id = "msg-fail-1",
                            timeMs = 1_000L,
                            fromMe = true,
                            text = "hello",
                            route = DmRoute.NOSTR,
                            transferFailed = true
                        )
                    )
                )
            )
        ).single()
        assertEquals("acct:$peerHex", merged.id)
        val retryKeys = merged.aliases + nostrAlias
        assertTrue(nostrAlias in retryKeys)
        assertFalse(merged.id == nostrAlias)
    }
}
