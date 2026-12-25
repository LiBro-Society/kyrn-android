package app.kyrn.board

import app.kyrn.link.sync.LinkEnvelope
import app.kyrn.link.sync.StoredEnvelope
import app.kyrn.nostr.NostrEvent
import app.kyrn.nostr.NostrKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class BoardServiceTest {
    private val me = TestNostrAuthor()
    private val bob = TestNostrAuthor()
    private var nowMs = 1_800_000_000_000L
    private val stores = mutableListOf<BoardStore>()
    private val services = mutableListOf<BoardService>()
    private val enqueued = mutableListOf<StoredEnvelope>()

    private fun newService(author: TestNostrAuthor = me): BoardService {
        val store = BoardStore.openNamedForTests(RuntimeEnvironment.getApplication(), null)
        stores += store
        return BoardService(
            store = store,
            enqueueEnvelope = { env -> enqueued.add(env); true },
            signEvent = { kind, content, tags, createdAt ->
                NostrEvent(
                    pubkey = author.pubHex,
                    createdAt = createdAt,
                    kind = kind,
                    tags = tags,
                    content = content
                ).sign(author.privHex)
            },
            ownPubkeyHexProvider = { author.pubHex },
            nicknameProvider = { "tester" },
            scope = CoroutineScope(Dispatchers.Unconfined),
            clock = { nowMs }
        ).also { services += it }
    }

    @After
    fun tearDown() {
        services.forEach { it.stop() }
        services.clear()
        stores.forEach { it.close() }
        stores.clear()
        enqueued.clear()
    }

    @Test
    fun `posting enqueues a signed 0x03 kind-1 board note and shows one item`() {
        val s = newService()
        s.start()
        assertTrue(s.post("  anyone at the market?  "))

        assertEquals(1, enqueued.size)
        val env = enqueued.single()
        assertEquals(LinkEnvelope.ENV_NEARBY_POST_KIND1, env.envType)
        assertTrue(env.isBoardPost)
        assertFalse(env.isDeletion)

        val ev = NostrEvent.fromJsonString(env.body.toString(Charsets.UTF_8))!!
        assertEquals(NostrKind.TEXT_NOTE, ev.kind)
        assertTrue(BoardService.hasBoardTag(ev))
        assertEquals("anyone at the market?", ev.content)
        assertTrue(ev.isValidSignature())

        val item = s.items.value.single()
        assertEquals(BoardSource.BOARD, item.source)
        assertTrue(item.isOwn)
        assertEquals(me.pubHex, item.accountKey)
    }

    @Test
    fun `posting rejects empty and oversized text and enqueues nothing`() {
        val s = newService()
        assertFalse(s.post("   "))
        assertFalse(s.post("a".repeat(BoardLimits.MAX_CONTENT_BYTES + 1)))
        assertTrue(enqueued.isEmpty())
        assertTrue(s.post("camp update ".repeat(50).take(BoardLimits.MAX_CONTENT_BYTES)))
    }

    @Test
    fun `deleting own post removes it locally and enqueues a signed kind-5 deletion`() {
        val s = newService()
        s.start()
        assertTrue(s.post("temporary note"))
        val itemId = s.items.value.single().id
        assertTrue(s.deletePost(itemId))
        assertTrue(s.items.value.isEmpty())
        assertEquals(2, enqueued.size)

        val delEnv = enqueued.last()
        assertTrue(delEnv.isDeletion)
        val delEv = NostrEvent.fromJsonString(delEnv.body.toString(Charsets.UTF_8))!!
        assertEquals(NostrKind.DELETION, delEv.kind)
        assertTrue(delEv.isValidSignature())
        assertFalse(s.deletePost(itemId))
    }

    @Test
    fun `bob post is stored and only bob can delete it with a valid kind-5 tombstone`() {
        val s = newService()
        s.start()
        val nowSec = (nowMs / 1_000L).toInt()
        val bobNote = bob.signBoardNote("market opens at nine", nowSec)
        assertTrue(s.onEnvelopeEvent(bobNote))
        assertEquals(1, s.items.value.size)
        assertEquals(bob.pubHex, s.items.value.single().accountKey)

        val forgedDel = me.signDeletion(bobNote.id, nowSec + 5)
        assertFalse(s.onEnvelopeEvent(forgedDel))
        assertEquals(1, s.items.value.size)

        val realDel = bob.signDeletion(bobNote.id, nowSec + 10)
        assertTrue(s.onEnvelopeEvent(realDel))
        assertTrue(s.items.value.isEmpty())
        assertFalse(s.onEnvelopeEvent(bobNote))
    }

    @Test
    fun `rejects bad signature, missing board tag, and far-future note`() {
        val s = newService()
        s.start()
        val nowSec = (nowMs / 1_000L).toInt()
        val good = bob.signBoardNote("valid", nowSec)
        assertFalse(s.onEnvelopeEvent(good.copy(sig = "00".repeat(64))))

        val untagged = NostrEvent(
            pubkey = bob.pubHex,
            createdAt = nowSec,
            kind = NostrKind.TEXT_NOTE,
            tags = emptyList(),
            content = "no board tag"
        ).sign(bob.privHex)
        assertFalse(s.onEnvelopeEvent(untagged))

        val future = bob.signBoardNote("future", nowSec + 3 * 3600)
        assertFalse(s.onEnvelopeEvent(future))
        assertTrue(s.items.value.isEmpty())
    }

    @Test
    fun `wipeAll clears items and tombstones`() {
        val s = newService()
        s.start()
        assertTrue(s.post("before wipe"))
        assertEquals(1, s.items.value.size)
        s.wipeAll()
        assertTrue(s.items.value.isEmpty())
        assertEquals(0, s.store.tombstoneCount())
    }

    @Test
    fun `forged signature notes do not drain victim spam guard bucket`() {
        val s = newService()
        val nowSec = (nowMs / 1_000L).toInt()
        repeat(10) { i ->
            val forged = bob.signBoardNote("forged payload $i", nowSec + i).copy(sig = "00".repeat(64))
            assertFalse(s.onEnvelopeEvent(forged))
        }
        val valid = bob.signBoardNote("real post from bob", nowSec + 20)
        assertTrue(s.onEnvelopeEvent(valid))
        assertEquals(1, s.items.value.size)
        assertEquals("real post from bob", s.items.value.first().text)
    }
}
