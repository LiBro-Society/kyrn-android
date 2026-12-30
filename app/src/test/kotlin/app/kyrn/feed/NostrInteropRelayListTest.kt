package app.kyrn.feed

import androidx.test.core.app.ApplicationProvider
import app.kyrn.nostr.NostrEvent
import app.kyrn.nostr.NostrKind
import app.kyrn.nostr.RelayListConfig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NostrInteropRelayListTest {
    private lateinit var db: FeedDatabase
    private val pub = "a".repeat(64)

    @Before
    fun setUp() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        db = FeedDatabase.getInstance(ctx)
        db.wipeAll()
    }

    @After
    fun tearDown() {
        db.wipeAll()
    }

    private fun fakeEvent(id: String, kind: Int, createdAt: Int = 1_797_000_000) = NostrEvent(
        id = id,
        pubkey = pub,
        createdAt = createdAt,
        kind = kind,
        tags = listOf(listOf("r", "wss://nos.lol")),
        content = "",
        sig = "b".repeat(128)
    )

    @Test
    fun relayListAndDmRelayListRequireTwoPublicRelaysExcludingFloorRelay() {
        val rlId = "1".repeat(64)
        val dmId = "2".repeat(64)
        db.enqueuePublish(fakeEvent(rlId, NostrKind.RELAY_LIST))
        db.enqueuePublish(fakeEvent(dmId, NostrKind.DM_RELAY_LIST))

        db.recordRelayOk(rlId, RelayListConfig.FLOOR_RELAY, accepted = true, message = null)
        db.recordRelayOk(rlId, "wss://nos.lol", accepted = true, message = null)
        assertTrue(db.getPendingPublishes().any { it.event.id == rlId })

        db.recordRelayOk(dmId, RelayListConfig.FLOOR_RELAY, accepted = true, message = null)
        db.recordRelayOk(dmId, "wss://relay.primal.net", accepted = true, message = null)
        assertTrue(db.getPendingPublishes().any { it.event.id == dmId })

        db.recordRelayOk(rlId, "wss://purplepag.es", accepted = true, message = null)
        db.recordRelayOk(dmId, "wss://nos.lol", accepted = true, message = null)
        assertTrue(db.getPendingPublishes().none { it.event.id == rlId || it.event.id == dmId })
    }

    @Test
    fun textNoteStillClearsAtTwoAcceptedRelaysIncludingFloorRelay() {
        val noteId = "3".repeat(64)
        db.enqueuePublish(fakeEvent(noteId, NostrKind.TEXT_NOTE))
        db.recordRelayOk(noteId, RelayListConfig.FLOOR_RELAY, accepted = true, message = null)
        assertTrue(db.getPendingPublishes().any { it.event.id == noteId })
        db.recordRelayOk(noteId, "wss://nos.lol", accepted = true, message = null)
        assertTrue(db.getPendingPublishes().none { it.event.id == noteId })
    }

    @Test
    fun newerDmRelayListSupersedesOlderPendingOne() {
        val oldId = "4".repeat(64)
        val newId = "5".repeat(64)
        db.enqueuePublish(fakeEvent(oldId, NostrKind.DM_RELAY_LIST, createdAt = 1_797_000_000))
        db.enqueuePublish(fakeEvent(newId, NostrKind.DM_RELAY_LIST, createdAt = 1_797_000_010))
        val pending = db.getPendingPublishes().filter { it.event.kind == NostrKind.DM_RELAY_LIST }
        assertEquals(listOf(newId), pending.map { it.event.id })
    }
}
