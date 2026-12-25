package app.kyrn

import android.content.Intent
import app.kyrn.service.NotifActionReceiver
import app.kyrn.util.KyrnConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class NotifActionReceiverTest {
    private val expectedToken = "ef".repeat(32)

    @Test
    fun acceptsValidStopNearbyAndMarkReadActions() {
        val stop = Intent(KyrnConstants.Intents.ACTION_STOP_NEARBY).apply {
            putExtra(KyrnConstants.Intents.EXTRA_INTERNAL_TOKEN, expectedToken)
        }
        assertEquals(
            NotifActionReceiver.ParsedAction.StopNearby,
            NotifActionReceiver.parseAction(stop, expectedToken)
        )

        val read = Intent(KyrnConstants.Intents.ACTION_MARK_READ).apply {
            putExtra(KyrnConstants.Intents.EXTRA_INTERNAL_TOKEN, expectedToken)
            putExtra(KyrnConstants.Intents.EXTRA_PEER_ID, "  peer_abc  ")
        }
        assertEquals(
            NotifActionReceiver.ParsedAction.MarkRead("peer_abc"),
            NotifActionReceiver.parseAction(read, expectedToken)
        )
    }

    @Test
    fun rejectsMissingOrForgedTokenAndUnknownActions() {
        assertNull(NotifActionReceiver.parseAction(null, expectedToken))
        assertNull(NotifActionReceiver.parseAction(Intent(), expectedToken))

        val noToken = Intent(KyrnConstants.Intents.ACTION_STOP_NEARBY)
        assertNull(NotifActionReceiver.parseAction(noToken, expectedToken))

        val forged = Intent(KyrnConstants.Intents.ACTION_STOP_NEARBY).apply {
            putExtra(KyrnConstants.Intents.EXTRA_INTERNAL_TOKEN, "00".repeat(32))
        }
        assertNull(NotifActionReceiver.parseAction(forged, expectedToken))

        val unknown = Intent("app.kyrn.action.UNKNOWN").apply {
            putExtra(KyrnConstants.Intents.EXTRA_INTERNAL_TOKEN, expectedToken)
        }
        assertNull(NotifActionReceiver.parseAction(unknown, expectedToken))
    }

    @Test
    fun rejectsBadPeerIdsOnMarkRead() {
        val badPeers = listOf(
            null,
            "",
            "   ",
            "x".repeat(KyrnConstants.Intents.MAX_PEER_ID_CHARS + 1),
            "bad\u0000peer",
            "bad\npeer",
            "bad\rpeer"
        )
        for (bad in badPeers) {
            val intent = Intent(KyrnConstants.Intents.ACTION_MARK_READ).apply {
                putExtra(KyrnConstants.Intents.EXTRA_INTERNAL_TOKEN, expectedToken)
                if (bad != null) putExtra(KyrnConstants.Intents.EXTRA_PEER_ID, bad)
            }
            assertNull(NotifActionReceiver.parseAction(intent, expectedToken))
        }
    }

    @Test
    fun fixedSeedRandomMutationsRejectCleanly() {
        val rng = Random(99112233L)
        val actions = arrayOf(
            KyrnConstants.Intents.ACTION_MARK_READ,
            KyrnConstants.Intents.ACTION_STOP_NEARBY,
            "evil.ACTION",
            ""
        )
        repeat(500) {
            val action = actions[rng.nextInt(actions.size)]
            val intent = Intent(action)
            if (rng.nextBoolean()) {
                val tok = buildString {
                    repeat(rng.nextInt(0, 80)) { append(rng.nextInt(32, 127).toChar()) }
                }
                intent.putExtra(KyrnConstants.Intents.EXTRA_INTERNAL_TOKEN, tok)
            }
            if (rng.nextBoolean()) {
                val peer = buildString {
                    repeat(rng.nextInt(0, 200)) { append(rng.nextInt(0, 128).toChar()) }
                }
                intent.putExtra(KyrnConstants.Intents.EXTRA_PEER_ID, peer)
            }
            assertNull(NotifActionReceiver.parseAction(intent, expectedToken))
        }
    }
}
