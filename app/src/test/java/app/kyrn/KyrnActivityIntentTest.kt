package app.kyrn

import android.content.ComponentName
import android.content.Intent
import app.kyrn.service.KyrnNotifier
import app.kyrn.util.KyrnConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class KyrnActivityIntentTest {
    private val expectedToken = "ab".repeat(32)
    private val targetClass = KyrnActivity::class.java.name

    @Test
    fun acceptsValidTokenizedIntentAndRejectsTokenlessComponentIntent() {
        val tokenIntent = Intent().apply {
            putExtra(KyrnConstants.Intents.EXTRA_INTERNAL_TOKEN, expectedToken)
            putExtra(KyrnConstants.Intents.EXTRA_OPEN_PRIVATE_CHAT, true)
            putExtra(KyrnConstants.Intents.EXTRA_PEER_ID, "  nostr_0123456789abcdef  ")
        }
        val req1 = KyrnActivity.parseNotificationNavigationRequest(
            intent = tokenIntent,
            expectedToken = expectedToken,
            expectedComponentClass = targetClass
        )
        assertNotNull(req1)
        assertEquals("nostr_0123456789abcdef", req1?.peerID)

        val tokenlessComponentIntent = Intent().apply {
            component = ComponentName("app.kyrn", targetClass)
            putExtra(KyrnConstants.Intents.EXTRA_OPEN_PRIVATE_CHAT, true)
            putExtra(KyrnConstants.Intents.EXTRA_PEER_ID, "peer1234")
        }
        assertNull(
            KyrnActivity.parseNotificationNavigationRequest(
                intent = tokenlessComponentIntent,
                expectedToken = expectedToken,
                expectedComponentClass = targetClass
            )
        )
    }

    @Test
    fun rejectsNullForgedWrongComponentAndMissingExtras() {
        assertNull(KyrnActivity.parseNotificationNavigationRequest(null, expectedToken, targetClass))

        val forged = Intent().apply {
            putExtra(KyrnConstants.Intents.EXTRA_INTERNAL_TOKEN, "cd".repeat(32))
            putExtra(KyrnConstants.Intents.EXTRA_OPEN_PRIVATE_CHAT, true)
            putExtra(KyrnConstants.Intents.EXTRA_PEER_ID, "peer1234")
        }
        assertNull(KyrnActivity.parseNotificationNavigationRequest(forged, expectedToken, targetClass))

        val wrongComponent = Intent().apply {
            component = ComponentName("com.evil", "com.evil.FakeActivity")
            putExtra(KyrnConstants.Intents.EXTRA_OPEN_PRIVATE_CHAT, true)
            putExtra(KyrnConstants.Intents.EXTRA_PEER_ID, "peer1234")
        }
        assertNull(KyrnActivity.parseNotificationNavigationRequest(wrongComponent, expectedToken, targetClass))

        val missingFlag = Intent().apply {
            putExtra(KyrnConstants.Intents.EXTRA_INTERNAL_TOKEN, expectedToken)
            putExtra(KyrnConstants.Intents.EXTRA_PEER_ID, "peer1234")
        }
        assertNull(KyrnActivity.parseNotificationNavigationRequest(missingFlag, expectedToken, targetClass))

        val missingPeer = Intent().apply {
            putExtra(KyrnConstants.Intents.EXTRA_INTERNAL_TOKEN, expectedToken)
            putExtra(KyrnConstants.Intents.EXTRA_OPEN_PRIVATE_CHAT, true)
        }
        assertNull(KyrnActivity.parseNotificationNavigationRequest(missingPeer, expectedToken, targetClass))
    }

    @Test
    fun rejectsEmptyOverlongAndControlCharPeerIds() {
        val badPeers = listOf(
            "",
            "   ",
            "a".repeat(KyrnConstants.Intents.MAX_PEER_ID_CHARS + 1),
            "peer\u0000id",
            "peer\nid",
            "peer\rid",
            "peer\tid",
            "peer\u007fid"
        )
        for (bad in badPeers) {
            val intent = Intent().apply {
                putExtra(KyrnConstants.Intents.EXTRA_INTERNAL_TOKEN, expectedToken)
                putExtra(KyrnConstants.Intents.EXTRA_OPEN_PRIVATE_CHAT, true)
                putExtra(KyrnConstants.Intents.EXTRA_PEER_ID, bad)
            }
            assertNull(
                "Expected rejection for peerID=$bad",
                KyrnActivity.parseNotificationNavigationRequest(intent, expectedToken, targetClass)
            )
        }
    }

    @Test
    fun fixedSeedRandomMutationsNeverCrashOrAcceptBadToken() {
        val rng = Random(20261221L)
        repeat(500) {
            val intent = Intent()
            if (rng.nextBoolean()) {
                val tok = buildString {
                    repeat(rng.nextInt(0, 80)) { append(rng.nextInt(32, 127).toChar()) }
                }
                intent.putExtra(KyrnConstants.Intents.EXTRA_INTERNAL_TOKEN, tok)
            }
            if (rng.nextBoolean()) {
                intent.component = ComponentName("app.kyrn", "app.kyrn.Other${rng.nextInt(5)}")
            }
            intent.putExtra(KyrnConstants.Intents.EXTRA_OPEN_PRIVATE_CHAT, rng.nextBoolean())
            if (rng.nextBoolean()) {
                val peer = buildString {
                    repeat(rng.nextInt(0, 200)) { append(rng.nextInt(0, 128).toChar()) }
                }
                intent.putExtra(KyrnConstants.Intents.EXTRA_PEER_ID, peer)
            }
            assertNull(
                KyrnActivity.parseNotificationNavigationRequest(
                    intent = intent,
                    expectedToken = KyrnNotifier.INTERNAL_INTENT_TOKEN,
                    expectedComponentClass = targetClass
                )
            )
        }
    }
}
