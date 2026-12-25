package app.kyrn.nostr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val NOW = 1_800_000_000L
private const val MIN = 1_796_860_800L
private const val A = "wss://nostr.wine"
private const val B = "wss://relay.damus.io"
private const val C = "wss://nos.lol"
private const val D = "wss://nostr.mom"

private class MemStorage(var value: String? = null, var history: String? = null) : RelayListState.Storage {
    var writes = 0
    var historyWrites = 0
    override fun read() = value
    override fun write(json: String?) {
        value = json
        writes++
    }
    override fun readInboxHistory() = history
    override fun writeInboxHistory(json: String?) {
        history = json
        historyWrites++
    }
}

class RelayListStateTest {
    private val signer = NostrIdentity.generate()
    private val floor = RelayListConfig.FLOOR_RELAY

    private val builtIn = EffectiveRelays(
        pool = RelayListState.BUILT_IN_POOL,
        inbox = Nip17InboxRelays.OWN_INBOX_RELAYS,
        fromList = false,
        fallback = false
    )

    private fun signedJson(
        identity: NostrIdentity = signer,
        kind: Int = RemoteRelayList.KIND,
        createdAt: Int = NOW.toInt(),
        pool: List<String>,
        inbox: List<String>,
        content: String = ""
    ): String {
        val tags = listOf(
            listOf("d", RemoteRelayList.D_TAG),
            listOf("v", RemoteRelayList.VERSION)
        ) + pool.map { listOf("relay", it, RemoteRelayList.MARKER_POOL) } +
            inbox.map { listOf("relay", it, RemoteRelayList.MARKER_INBOX) }
        return RemoteRelayList.toJson(
            NostrEvent(
                pubkey = identity.publicKeyHex,
                createdAt = createdAt,
                kind = kind,
                tags = tags,
                content = content
            ).sign(identity.privateKeyHex)
        )
    }

    private fun listJson(
        createdAt: Int = NOW.toInt(),
        pool: List<String>,
        inbox: List<String>,
        content: String = ""
    ): String = signedJson(createdAt = createdAt, pool = pool, inbox = inbox, content = content)

    private fun newState(
        storage: MemStorage,
        pinned: () -> Collection<String> = { listOf(signer.publicKeyHex) },
        now: () -> Long = { NOW }
    ): RelayListState = RelayListState(storage, pinnedKeys = pinned, nowSec = now, minCreatedAt = MIN)

    @Test
    fun freshStateIsBuiltInBeforeAndAfterLoad() {
        val state = newState(MemStorage())
        assertEquals(builtIn, state.effective.value)
        state.load()
        assertEquals(builtIn, state.effective.value)
    }

    @Test
    fun offerValidListSetsEffectiveRelays() {
        val withFloor = listJson(pool = listOf(floor, B, A), inbox = listOf(B))
        val storage = MemStorage()
        val state = newState(storage)
        assertTrue(state.offer(withFloor))
        assertEquals(listOf(floor, B, A), state.effective.value.pool)
        assertEquals(listOf(B), state.effective.value.inbox)
        assertTrue(state.effective.value.fromList)
        assertFalse(state.effective.value.fallback)
        assertEquals(withFloor, storage.value)

        val withoutFloor = listJson(pool = listOf(B, A, C), inbox = listOf(B))
        val state2 = newState(MemStorage())
        assertTrue(state2.offer(withoutFloor))
        assertEquals(listOf(floor, B, A, C), state2.effective.value.pool)
    }

    @Test
    fun newerReplacesOlderAndEqualDoesNot() {
        val storage = MemStorage()
        val state = newState(storage)
        val first = listJson(pool = listOf(floor, B, A), inbox = listOf(B))
        assertTrue(state.offer(first))

        val newer = listJson(createdAt = NOW.toInt() + 10, pool = listOf(floor, C, D), inbox = listOf(C))
        assertTrue(state.offer(newer))
        assertEquals(listOf(floor, C, D), state.effective.value.pool)
        assertEquals(newer, storage.value)

        val older = listJson(createdAt = NOW.toInt() - 10, pool = listOf(floor, B, A), inbox = listOf(B))
        val before = state.effective.value
        val writesBefore = storage.writes
        assertFalse(state.offer(older))
        assertEquals(before, state.effective.value)
        assertEquals(newer, storage.value)
        assertEquals(writesBefore, storage.writes)

        assertFalse(state.offer(newer))

        val sameTimeOther = listJson(
            createdAt = NOW.toInt() + 10,
            pool = listOf(floor, B, A),
            inbox = listOf(B),
            content = "other"
        )
        assertFalse(state.offer(sameTimeOther))
        assertEquals(listOf(floor, C, D), state.effective.value.pool)
        assertEquals(newer, storage.value)
    }

    @Test
    fun rejectedListsAreNotStored() {
        val storage = MemStorage()
        val state = newState(storage)
        val otherSigner = NostrIdentity.generate()
        assertFalse(state.offer(signedJson(identity = otherSigner, pool = listOf(floor, B, A), inbox = listOf(B))))
        assertFalse(state.offer(signedJson(kind = 1, pool = listOf(floor, B, A), inbox = listOf(B))))
        assertEquals(0, storage.writes)
        assertNull(storage.value)
        assertEquals(builtIn, state.effective.value)
        assertNull(state.current())
    }

    @Test
    fun reloadReverifiesCachedList() {
        val storage = MemStorage()
        val state1 = newState(storage)
        assertTrue(state1.offer(listJson(pool = listOf(floor, B, A), inbox = listOf(B))))
        val before = state1.effective.value

        val state2 = newState(storage)
        state2.load()
        assertEquals(before, state2.effective.value)
    }

    @Test
    fun tamperedOrInvalidCacheFallsBackToBuiltIn() {
        val json = listJson(pool = listOf(floor, B, A), inbox = listOf(B))
        val tampered = json.replace("relay.damus.io", "relay.evil.io")
        assertTrue(tampered != json)

        val control = newState(MemStorage(json))
        control.load()
        assertTrue(control.effective.value.fromList)

        val tamperedState = newState(MemStorage(tampered))
        tamperedState.load()
        assertEquals(builtIn, tamperedState.effective.value)

        val garbage = newState(MemStorage("garbage"))
        garbage.load()
        assertEquals(builtIn, garbage.effective.value)

        val unpinned = newState(MemStorage(json), pinned = { emptyList<String>() })
        unpinned.load()
        assertEquals(builtIn, unpinned.effective.value)

        val futureDated = newState(MemStorage(json), now = { NOW - 3600 })
        futureDated.load()
        assertEquals(builtIn, futureDated.effective.value)
    }

    @Test
    fun staleCacheIsIgnored() {
        val stale = listJson(createdAt = (MIN - 1).toInt(), pool = listOf(floor, B, A), inbox = listOf(B))
        val offerState = newState(MemStorage())
        assertFalse(offerState.offer(stale))

        val storage = MemStorage(stale)
        val state = newState(storage)
        state.load()
        assertEquals(builtIn, state.effective.value)
    }

    @Test
    fun wipeClearsStorageAndSameListCanBeAcceptedAgain() {
        val storage = MemStorage()
        val state = newState(storage)
        val json = listJson(pool = listOf(floor, B, A), inbox = listOf(B))
        assertTrue(state.offer(json))

        state.wipe()
        assertNull(storage.value)
        assertEquals(builtIn, state.effective.value)

        assertTrue(state.offer(json))
        assertEquals(json, storage.value)
    }

    @Test
    fun fallbackWhenAllListPoolRelaysDropOut() {
        val json = listJson(pool = listOf(floor, A, B), inbox = listOf(C))

        val state = newState(MemStorage())
        assertTrue(state.offer(json))
        state.onHealthUpdated { url, _ -> url != floor }
        assertEquals(EffectiveRelays(RelayListState.BUILT_IN_POOL, listOf(C), fromList = true, fallback = true), state.effective.value)
        assertNotNull(state.current())
        assertEquals(listOf(floor, A, B), state.current()?.pool)

        val onlyA = newState(MemStorage())
        assertTrue(onlyA.offer(json))
        onlyA.onHealthUpdated { url, _ -> url == A }
        assertFalse(onlyA.effective.value.fallback)
        assertEquals(listOf(floor, A, B), onlyA.effective.value.pool)

        val onlyFloor = newState(MemStorage())
        assertTrue(onlyFloor.offer(json))
        onlyFloor.onHealthUpdated { url, _ -> url == floor }
        assertFalse(onlyFloor.effective.value.fallback)
    }

    @Test
    fun fallbackHoldsUntilRecheck() {
        val json = listJson(pool = listOf(floor, A, B), inbox = listOf(C))
        val state = newState(MemStorage())
        assertTrue(state.offer(json))
        state.onHealthUpdated { url, _ -> url != floor }
        assertTrue(state.effective.value.fallback)

        state.onHealthUpdated { _, _ -> false }
        assertTrue(state.effective.value.fallback)

        state.recheck(5000L)
        assertFalse(state.effective.value.fallback)
        assertEquals(listOf(floor, A, B), state.effective.value.pool)

        state.onHealthUpdated { _, since -> since == 5000L }
        assertTrue(state.effective.value.fallback)
        assertEquals(RelayListState.BUILT_IN_POOL, state.effective.value.pool)
    }

    @Test
    fun newAcceptedListClearsFallback() {
        val state = newState(MemStorage())
        assertTrue(state.offer(listJson(pool = listOf(floor, A, B), inbox = listOf(C))))
        state.onHealthUpdated { url, _ -> url != floor }
        assertTrue(state.effective.value.fallback)

        val newer = listJson(createdAt = NOW.toInt() + 10, pool = listOf(floor, C, D), inbox = listOf(C))
        assertTrue(state.offer(newer))
        assertFalse(state.effective.value.fallback)
        assertEquals(listOf(floor, C, D), state.effective.value.pool)
    }

    @Test
    fun removedRelaysNeverIncludesFloor() {
        assertEquals(setOf(B), RelayListLogic.removedRelays(setOf(floor, A, B), setOf(floor, A, C)))
        assertEquals(emptySet<String>(), RelayListLogic.removedRelays(setOf(floor, A), setOf(A)))
        assertEquals(emptySet<String>(), RelayListLogic.removedRelays(setOf(floor), emptySet()))
    }

    @Test
    fun listSurvivesWithoutWipe() {
        val storage = MemStorage()
        val state = newState(storage)
        val json = listJson(pool = listOf(floor, B, A), inbox = listOf(B))
        assertTrue(state.offer(json))
        assertTrue(state.effective.value.fromList)
        assertEquals(json, storage.value)
    }

    @Test
    fun cachedListAtStartIsAChangeFromTheBuiltInLists() {
        val storage = MemStorage(listJson(pool = listOf(floor, A, B, C), inbox = listOf(B)))
        val state = newState(storage)
        val baseline = RelayListLogic.relaysOf(state.effective.value)
        assertEquals(RelayListLogic.relaysOf(builtIn), baseline)

        state.load()
        val change = RelayListLogic.change(baseline, RelayListLogic.relaysOf(state.effective.value))
        assertNotNull(change)
        assertEquals(setOf(A, B), change!!.added)
        val expectedRemoved = RelayListLogic.relaysOf(builtIn) - setOf(floor, A, B, C)
        assertEquals(expectedRemoved, change.removed)
        assertFalse(floor in change.removed)
        assertFalse(C in change.removed)
    }

    @Test
    fun sameRelaysInAnotherOrderIsNoChange() {
        assertNull(RelayListLogic.change(setOf(floor, A, B), setOf(B, floor, A)))
        assertNull(RelayListLogic.change(RelayListLogic.relaysOf(builtIn), RelayListLogic.relaysOf(builtIn)))
    }

    @Test
    fun changeAddsNewAndReleasesDroppedButNeverFloor() {
        val change = RelayListLogic.change(setOf(floor, A, B), setOf(A, C))!!
        assertEquals(setOf(C), change.added)
        assertEquals(setOf(B), change.removed)
    }

    @Test
    fun emptyCacheAtStartIsNoChange() {
        val state = newState(MemStorage())
        val baseline = RelayListLogic.relaysOf(state.effective.value)
        state.load()
        assertNull(RelayListLogic.change(baseline, RelayListLogic.relaysOf(state.effective.value)))
    }

    @Test
    fun fetchWaitsForThreePoolRelaysOrTheWholeSmallerPool() {
        assertEquals(3, RelayListLogic.fetchQuorum(6))
        assertEquals(3, RelayListLogic.fetchQuorum(3))
        assertEquals(2, RelayListLogic.fetchQuorum(2))
        assertEquals(1, RelayListLogic.fetchQuorum(0))
    }

    private fun sets(state: RelayListState) = state.knownInboxSets().map { it.toSet() }

    @Test
    fun knownInboxSetsAreBuiltInWhenNoListWasSeen() {
        val state = newState(MemStorage())
        state.load()
        assertEquals(listOf(Nip17InboxRelays.OWN_INBOX_RELAYS.toSet()), sets(state))
    }

    @Test
    fun acceptedListsAreRememberedAndSurviveRestart() {
        val storage = MemStorage()
        val state = newState(storage)
        state.load()
        assertTrue(state.offer(listJson(createdAt = NOW.toInt() - 10, pool = listOf(floor, A, B), inbox = listOf(A))))
        assertTrue(state.offer(listJson(pool = listOf(floor, A, B), inbox = listOf(B, C))))
        val builtInSet = Nip17InboxRelays.OWN_INBOX_RELAYS.toSet()
        assertEquals(listOf(builtInSet, setOf(B, C), setOf(A)), sets(state))

        val restarted = newState(storage)
        restarted.load()
        assertEquals(listOf(builtInSet, setOf(B, C), setOf(A)), sets(restarted))
        assertEquals(listOf(listOf(A), listOf(B, C)), InboxSetHistory.decode(storage.history))
    }

    @Test
    fun rejectedOrOlderListsAreNotRemembered() {
        val storage = MemStorage()
        val state = newState(storage)
        assertTrue(state.offer(listJson(pool = listOf(floor, A, B), inbox = listOf(A))))
        assertFalse(state.offer(listJson(createdAt = NOW.toInt() - 10, pool = listOf(floor, A, B), inbox = listOf(C))))
        assertFalse(state.offer(signedJson(identity = NostrIdentity.generate(), pool = listOf(floor, A, B), inbox = listOf(D))))
        assertEquals(listOf(listOf(A)), InboxSetHistory.decode(storage.history))
    }

    @Test
    fun cachedListIsRememberedOnLoad() {
        val storage = MemStorage(listJson(pool = listOf(floor, A, B), inbox = listOf(C)))
        val state = newState(storage)
        state.load()
        assertEquals(listOf(listOf(C)), InboxSetHistory.decode(storage.history))
        assertTrue(setOf(C) in sets(state))
    }

    @Test
    fun historyKeepsTheNewestEight() {
        val singles = listOf(A, B, C, D).map { listOf(it) }
        val pairs = listOf(listOf(A, B), listOf(A, C), listOf(A, D), listOf(B, C), listOf(B, D), listOf(C, D))
        val all = singles + pairs
        var h = emptyList<List<String>>()
        all.forEach { h = InboxSetHistory.add(h, it) }
        assertEquals(InboxSetHistory.MAX, h.size)
        assertEquals(all.takeLast(InboxSetHistory.MAX), h)

        val again = InboxSetHistory.add(h, listOf(D, C))
        assertEquals(InboxSetHistory.MAX, again.size)
        assertEquals(listOf(D, C), again.last())
        assertEquals(1, again.count { it.toSet() == setOf(C, D) })

        val storage = MemStorage()
        val state = newState(storage)
        all.forEachIndexed { i, inbox ->
            assertTrue(state.offer(listJson(createdAt = NOW.toInt() - 100 + i, pool = listOf(floor, A, B), inbox = inbox)))
        }
        val kept = InboxSetHistory.decode(storage.history)
        assertEquals(all.takeLast(InboxSetHistory.MAX), kept)
        assertFalse(setOf(A) in sets(state))
    }

    @Test
    fun wipeClearsTheHistory() {
        val storage = MemStorage()
        val state = newState(storage)
        assertTrue(state.offer(listJson(pool = listOf(floor, A, B), inbox = listOf(C))))
        state.wipe()
        assertNull(storage.history)
        assertEquals(listOf(Nip17InboxRelays.OWN_INBOX_RELAYS.toSet()), sets(state))
        val restarted = newState(storage)
        restarted.load()
        assertEquals(listOf(Nip17InboxRelays.OWN_INBOX_RELAYS.toSet()), sets(restarted))
    }

    @Test
    fun tamperedHistoryIsReadWithTheSameRules() {
        assertEquals(emptyList<List<String>>(), InboxSetHistory.decode(null))
        assertEquals(emptyList<List<String>>(), InboxSetHistory.decode("not json"))
        assertEquals(emptyList<List<String>>(), InboxSetHistory.decode("{\"a\":1}"))
        val mixed = "[[\"$A\",\"$A/\"],5,[],[\"http://x.example\"],[\"$B\",{}],[\"wss://10.0.0.1\",\"$C\"]," +
            "[\"$A\",\"$B\",\"$C\",\"$D\"]]"
        assertEquals(listOf(listOf(A)), InboxSetHistory.decode(mixed))
        val tooMany = (0 until 12).joinToString(",", "[", "]") { "[\"wss://r$it.example\"]" }
        val read = InboxSetHistory.decode(tooMany)
        assertEquals(InboxSetHistory.MAX, read.size)
        assertEquals(listOf("wss://r11.example"), read.last())

        val state = newState(MemStorage(history = mixed))
        state.load()
        assertEquals(listOf(Nip17InboxRelays.OWN_INBOX_RELAYS.toSet(), setOf(A)), sets(state))
    }

    @Test
    fun connectedPoolCountIgnoresRelaysOutsideThePool() {
        val pool = listOf(floor, A, B, C)
        assertEquals(2, RelayListLogic.connectedPoolCount(listOf(floor, A, D, "wss://extra.example"), pool))
        assertEquals(1, RelayListLogic.connectedPoolCount(listOf(A, A), pool))
        assertEquals(0, RelayListLogic.connectedPoolCount(emptyList(), pool))
    }
}
