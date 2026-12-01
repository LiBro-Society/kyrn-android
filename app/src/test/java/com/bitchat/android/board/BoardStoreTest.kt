package com.bitchat.android.board

import android.os.Build
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.P], manifest = Config.NONE)
class BoardStoreTest {

    private val t0 = 1_800_000_000_000L
    private val peerA = "aaaaaaaaaaaaaaaa"
    private val peerB = "bbbbbbbbbbbbbbbb"
    private val bytes = byteArrayOf(1, 2, 3)

    private fun store(name: String? = null) =
        BoardStore.openNamedForTests(RuntimeEnvironment.getApplication(), name)

    private fun BoardStore.post(a: TestAuthor, text: String, now: Long, n: Int = 1, peer: String? = peerA, created: Long = now) =
        ingestPost(a.post(text, created, n), bytes, peer, null, false, now)

    @Test
    fun `items survive a restart`() {
        val name = "board_restart_${UUID.randomUUID()}.db"
        val a = TestAuthor(1)
        val first = store(name)
        assertEquals(IngestResult.ACCEPTED, first.post(a, "hello board", t0))
        assertEquals(
            IngestResult.ACCEPTED,
            first.ingestPublic("ab12", peerB, "stock", null, "hello from stock", t0, t0)
        )
        val tomb = a.tombstone(a.postId(9), t0)
        assertEquals(IngestResult.ACCEPTED, first.ingestTombstone(tomb, bytes, t0))
        first.close()

        val second = store(name)
        second.refresh(t0 + 1000)
        val items = second.items.value
        assertEquals(2, items.size)
        assertEquals(setOf("hello board", "hello from stock"), items.map { it.text }.toSet())
        assertEquals(setOf(BoardSource.BOARD, BoardSource.PUBLIC_MESH), items.map { it.source }.toSet())
        // the tombstone survived too: that post can no longer enter
        assertEquals(IngestResult.REJECTED, second.post(a, "deleted earlier", t0 + 2000, n = 9))
        second.close()
    }

    @Test
    fun `items expire after seven days`() {
        val s = store()
        val a = TestAuthor(2)
        s.post(a, "board", t0)
        s.ingestPublic("c1", peerB, "stock", null, "public", t0, t0)
        assertEquals(2, s.currentItems(t0 + 7 * DAY_MS - 1).size)
        assertEquals(0, s.currentItems(t0 + 7 * DAY_MS).size)
        s.sweep(t0 + 7 * DAY_MS)
        assertEquals(0, s.items.value.size)
        assertTrue(s.syncPackets(t0 + 7 * DAY_MS).isEmpty())
        s.close()
    }

    @Test
    fun `a post that is already expired or dated in the future is rejected`() {
        val s = store()
        val a = TestAuthor(3)
        // created 8 days ago, 7 day lifetime: expired
        assertEquals(IngestResult.REJECTED, s.post(a, "old", t0, created = t0 - 8 * DAY_MS))
        // created 2 hours ahead (clock skew allowance is 1 hour)
        assertEquals(IngestResult.REJECTED, s.post(a, "future", t0, n = 2, created = t0 + 2 * 60 * 60 * 1000L))
        // created 30 minutes ahead is fine
        assertEquals(IngestResult.ACCEPTED, s.post(a, "soon", t0, n = 3, created = t0 + 30 * 60 * 1000L))
        s.close()
    }

    @Test
    fun `at most five live posts per author, oldest evicted`() {
        val s = store()
        val a = TestAuthor(4)
        for (i in 1..7) s.post(a, "post $i", t0 + i * 1000L, n = i, created = t0 + i * 1000L)
        val texts = s.currentItems(t0 + 10_000).map { it.text }
        assertEquals(listOf("post 7", "post 6", "post 5", "post 4", "post 3"), texts)
        s.close()
    }

    @Test
    fun `at most 200 board posts in total`() {
        val s = store()
        var n = 0
        for (author in 1..41) {
            val a = TestAuthor(author * 3)
            for (k in 1..5) {
                n++
                s.post(a, "p$n", t0 + n * 10L, n = author * 10 + k, created = t0 + n * 10L)
            }
        }
        val items = s.currentItems(t0 + 100_000)
        assertEquals(BoardLimits.MAX_POSTS, items.size)
        // newest kept, the five oldest dropped
        assertFalse(items.any { it.text == "p1" })
        assertTrue(items.any { it.text == "p205" })
        s.close()
    }

    @Test
    fun `public caps hold per sender and in total and never evict board posts`() {
        val s = store()
        val a = TestAuthor(5)
        s.post(a, "board survives", t0)
        for (i in 1..25) s.ingestPublic("a$i", peerB, "b", null, "m$i", t0 + i, t0 + i)
        val fromB = s.currentItems(t0 + 100).filter { it.source == BoardSource.PUBLIC_MESH }
        assertEquals(BoardLimits.MAX_PUBLIC_PER_PEER, fromB.size)
        assertFalse(fromB.any { it.text == "m5" })
        for (p in 1..20) {
            val peer = "%016x".format(p)
            for (i in 1..20) s.ingestPublic("p${p}_$i", peer, "n$p", null, "t$p-$i", t0 + 1000L * p + i, t0 + 1000L * p + i)
        }
        val all = s.currentItems(t0 + 100_000)
        assertEquals(BoardLimits.MAX_PUBLIC, all.count { it.source == BoardSource.PUBLIC_MESH })
        assertTrue(all.any { it.text == "board survives" })
        s.close()
    }

    @Test
    fun `public message and board post from one peer within two minutes are one item`() {
        val s = store()
        val a = TestAuthor(6)
        // board first, public copy afterwards: public copy is not stored
        s.post(a, "same words", t0)
        assertEquals(
            IngestResult.DUPLICATE,
            s.ingestPublic("d1", peerA, "x", null, "same words", t0 + 60_000, t0 + 60_000)
        )
        assertEquals(1, s.currentItems(t0 + 61_000).size)
        assertEquals(BoardSource.BOARD, s.currentItems(t0 + 61_000)[0].source)

        // public first, board post afterwards: the public row is replaced
        val s2 = store()
        s2.ingestPublic("d2", peerA, "x", null, "other words", t0, t0)
        s2.post(a, "other words", t0 + 90_000, n = 2, created = t0 + 90_000)
        val items = s2.currentItems(t0 + 91_000)
        assertEquals(1, items.size)
        assertEquals(BoardSource.BOARD, items[0].source)
        s.close(); s2.close()
    }

    @Test
    fun `dedup does not merge different peers different text or a longer gap`() {
        val s = store()
        val a = TestAuthor(7)
        s.post(a, "words", t0, peer = peerA)
        // other peer, same text
        assertEquals(IngestResult.ACCEPTED, s.ingestPublic("e1", peerB, "b", null, "words", t0, t0))
        // same peer, other text
        assertEquals(IngestResult.ACCEPTED, s.ingestPublic("e2", peerA, "a", null, "different", t0, t0))
        // same peer, same text, over two minutes later
        assertEquals(
            IngestResult.ACCEPTED,
            s.ingestPublic("e3", peerA, "a", null, "words", t0 + 3 * 60_000, t0 + 3 * 60_000)
        )
        assertEquals(4, s.currentItems(t0 + 4 * 60_000).size)
        // the same public packet twice is one row
        assertEquals(IngestResult.DUPLICATE, s.ingestPublic("e3", peerA, "a", null, "words", t0 + 3 * 60_000, t0 + 3 * 60_000))
        s.close()
    }

    @Test
    fun `a post for another geohash is valid but not kept`() {
        val s = store()
        val a = TestAuthor(8)
        val r = s.ingestPost(a.post("far away", t0, geohash = "9q8yy"), bytes, peerA, null, false, t0)
        assertEquals(IngestResult.NOT_STORED_VALID, r)
        assertEquals(0, s.currentItems(t0).size)
        s.close()
    }

    @Test
    fun `tombstone removes the post and blocks it, only for its author`() {
        val s = store()
        val a = TestAuthor(9)
        val b = TestAuthor(10)
        s.post(a, "mine", t0)
        // another key cannot delete it
        assertEquals(IngestResult.REJECTED, s.ingestTombstone(b.tombstone(a.postId(1), t0 + 1), bytes, t0 + 1))
        assertEquals(1, s.currentItems(t0 + 2).size)
        // the author can
        assertEquals(IngestResult.ACCEPTED, s.ingestTombstone(a.tombstone(a.postId(1), t0 + 5), bytes, t0 + 5))
        assertEquals(0, s.currentItems(t0 + 6).size)
        assertEquals(IngestResult.DUPLICATE, s.ingestTombstone(a.tombstone(a.postId(1), t0 + 5), bytes, t0 + 6))
        assertEquals(IngestResult.REJECTED, s.post(a, "mine", t0 + 7))
        // tombstones go out in sync until the post's original expiry
        assertEquals(1, s.syncPackets(t0 + 8).size)
        assertTrue(s.syncPackets(t0 + 7 * DAY_MS + 1).isEmpty())
        s.close()
    }

    @Test
    fun `orphan tombstones are capped per author and in total`() {
        val s = store()
        val one = TestAuthor(20)
        for (i in 1..8) s.ingestTombstone(one.tombstone(one.postId(i), t0 + i), bytes, t0 + i)
        assertEquals(BoardLimits.MAX_ORPHAN_TOMBSTONES_PER_AUTHOR, s.tombstoneCount())
        for (author in 1..30) {
            val a = TestAuthor(100 + author)
            for (i in 1..5) s.ingestTombstone(a.tombstone(a.postId(i), t0 + 1000L * author + i), bytes, t0 + 1000L * author + i)
        }
        assertEquals(BoardLimits.MAX_ORPHAN_TOMBSTONES, s.tombstoneCount())
        s.close()
    }

    @Test
    fun `tombstone dated in the future is rejected`() {
        val s = store()
        val a = TestAuthor(30)
        assertEquals(
            IngestResult.REJECTED,
            s.ingestTombstone(a.tombstone(a.postId(1), t0 + 2 * 60 * 60 * 1000L), bytes, t0)
        )
        s.close()
    }

    @Test
    fun `own post can be looked up for deletion, others cannot`() {
        val s = store()
        val a = TestAuthor(40)
        s.ingestPost(a.post("own", t0), bytes, peerA, null, true, t0)
        s.ingestPost(a.post("not own", t0, n = 2), bytes, peerA, null, false, t0)
        assertNotNull(s.ownPost(BoardStore.boardRowId(BoardStore.hex(a.postId(1)))))
        assertEquals(null, s.ownPost(BoardStore.boardRowId(BoardStore.hex(a.postId(2)))))
        s.close()
    }

    @Test
    fun `newest first and account key is kept`() {
        val s = store()
        val a = TestAuthor(50)
        s.ingestPost(a.post("older", t0, n = 1), bytes, peerA, "acc-key", false, t0)
        s.ingestPost(a.post("newer", t0 + 5000, n = 2), bytes, peerA, "acc-key", false, t0 + 5000)
        val items = s.currentItems(t0 + 6000)
        assertEquals(listOf("newer", "older"), items.map { it.text })
        assertEquals("acc-key", items[0].accountKey)
        assertEquals(peerA, items[0].senderPeer)
        s.close()
    }
}
