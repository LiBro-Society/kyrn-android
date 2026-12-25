package app.kyrn.board

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class BoardStoreTest {
    private val t0 = 1_800_000_000_000L
    private val peerB = "bbbbbbbbbbbbbbbb"

    private fun store(name: String? = null) =
        BoardStore.openNamedForTests(RuntimeEnvironment.getApplication(), name)

    @Test
    fun `items survive a restart`() {
        val name = "board_r_${UUID.randomUUID().toString().take(8)}.db"
        val a = TestNostrAuthor()
        val id1 = "11".repeat(32)
        val idDeleted = "99".repeat(32)
        val first = store(name)
        assertEquals(
            IngestResult.ACCEPTED,
            first.ingestNostrBoardPost(id1, a.pubHex, "alice", "hello board", t0, false, t0)
        )
        assertEquals(
            IngestResult.ACCEPTED,
            first.ingestPublic("ab12", peerB, "stock", null, "hello from stock", t0, t0)
        )
        assertEquals(
            IngestResult.ACCEPTED,
            first.ingestNostrDeletion(idDeleted, a.pubHex, t0, t0)
        )
        first.close()

        val second = store(name)
        second.refresh(t0 + 1000)
        val items = second.items.value
        assertEquals(2, items.size)
        assertEquals(setOf("hello board", "hello from stock"), items.map { it.text }.toSet())
        assertEquals(
            IngestResult.REJECTED,
            second.ingestNostrBoardPost(idDeleted, a.pubHex, "alice", "deleted earlier", t0 + 2000, false, t0 + 2000)
        )
        second.close()
    }

    @Test
    fun `items expire after seven days`() {
        val s = store()
        val a = TestNostrAuthor()
        s.ingestNostrBoardPost("22".repeat(32), a.pubHex, "alice", "board", t0, false, t0)
        s.ingestPublic("c1", peerB, "stock", null, "public", t0, t0)
        assertEquals(2, s.currentItems(t0 + 7 * DAY_MS - 1).size)
        assertEquals(0, s.currentItems(t0 + 7 * DAY_MS).size)
        s.sweep(t0 + 7 * DAY_MS)
        assertEquals(0, s.items.value.size)
        assertTrue(s.syncPackets(t0 + 7 * DAY_MS).isEmpty())
        s.close()
    }

    @Test
    fun `expired or far-future post is rejected`() {
        val s = store()
        val a = TestNostrAuthor()
        assertEquals(
            IngestResult.REJECTED,
            s.ingestNostrBoardPost("33".repeat(32), a.pubHex, "alice", "old", t0 - 8 * DAY_MS, false, t0)
        )
        assertEquals(
            IngestResult.REJECTED,
            s.ingestNostrBoardPost("44".repeat(32), a.pubHex, "alice", "future", t0 + 2 * 3600_000L, false, t0)
        )
        assertEquals(
            IngestResult.ACCEPTED,
            s.ingestNostrBoardPost("55".repeat(32), a.pubHex, "alice", "soon", t0 + 30 * 60_000L, false, t0)
        )
        s.close()
    }

    @Test
    fun `at most five live posts per author, oldest evicted`() {
        val s = store()
        val a = TestNostrAuthor()
        for (i in 1..7) {
            s.ingestNostrBoardPost(
                "%064x".format(i),
                a.pubHex,
                "alice",
                "post $i",
                t0 + i * 1000L,
                false,
                t0 + i * 1000L
            )
        }
        val texts = s.currentItems(t0 + 10_000).map { it.text }
        assertEquals(listOf("post 7", "post 6", "post 5", "post 4", "post 3"), texts)
        s.close()
    }

    @Test
    fun `wipeAll clears items and tombstones`() {
        val s = store()
        val a = TestNostrAuthor()
        s.ingestNostrBoardPost("66".repeat(32), a.pubHex, "alice", "hello", t0, true, t0)
        s.ingestNostrDeletion("77".repeat(32), a.pubHex, t0, t0)
        s.wipeAll()
        assertTrue(s.items.value.isEmpty())
        assertEquals(0, s.tombstoneCount())
        s.close()
    }
}
