package app.kyrn.board

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class BoardAccountKeyFillTest {
    private val t0 = 1_800_000_000_000L
    private val acct = "ab".repeat(32)
    private val otherAcct = "cd".repeat(32)

    private fun store() = BoardStore.openNamedForTests(RuntimeEnvironment.getApplication(), null)

    @Test
    fun `public message with no account key is filled only when signing key matches`() {
        val s = store()
        val victim = "11".repeat(32)
        val attacker = "22".repeat(32)
        assertEquals(
            IngestResult.ACCEPTED,
            s.ingestPublic("ab12", "p1", "stock", null, "victim words", t0, t0, signingKeyHex = victim)
        )
        assertEquals(
            IngestResult.ACCEPTED,
            s.ingestPublic("ab13", "p1", "stock", null, "spoofed words", t0 + 1, t0 + 1, signingKeyHex = attacker)
        )

        assertEquals(1, s.fillMissingAccountKey(victim, "p1", acct, t0 + 1000))
        val byText = s.currentItems(t0 + 1000).associateBy { it.text }
        assertEquals(acct, byText.getValue("victim words").accountKey)
        assertEquals(BoardSource.PUBLIC_MESH, byText.getValue("victim words").source)
        assertNull(byText.getValue("spoofed words").accountKey)
        s.close()
    }

    @Test
    fun `nostr board post already carries its account key and is not overwritten`() {
        val s = store()
        val a = TestNostrAuthor()
        assertEquals(
            IngestResult.ACCEPTED,
            s.ingestNostrBoardPost("aa".repeat(32), a.pubHex, "alice", "bound post", t0, false, t0)
        )
        assertEquals(0, s.fillMissingAccountKey(a.pubHex, "p1", otherAcct, t0 + 1000))
        assertEquals(a.pubHex, s.currentItems(t0 + 1000).single().accountKey)
        s.close()
    }
}
