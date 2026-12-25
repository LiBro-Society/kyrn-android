package app.kyrn.feed

import android.Manifest
import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.kyrn.nostr.NostrKeyCrypto
import app.kyrn.nostr.NostrEvent
import app.kyrn.nostr.NostrKind
import app.kyrn.service.PermissionController
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class FeedDatabaseAndPermissionsTest {
    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        FeedDatabase.getInstance(app).wipeAll()
    }

    @After
    fun tearDown() {
        FeedDatabase.getInstance(app).wipeAll()
    }

    @Test
    fun sqliteProfileCacheKeepsNewestVersionAndIgnoresOlder() {
        val db = FeedDatabase.getInstance(app)
        val (priv, pub) = NostrKeyCrypto.generateKeyPair()

        val oldEv = NostrEvent.createMetadata("""{"name":"old"}""", pub, priv, createdAt = 1_700_000_000)
        val newEv = NostrEvent.createMetadata("""{"name":"new"}""", pub, priv, createdAt = 1_700_000_100)

        assertEquals(oldEv.id, db.putProfileIfNewer(oldEv).id)
        assertEquals(newEv.id, db.putProfileIfNewer(newEv).id)
        assertEquals(newEv.id, db.putProfileIfNewer(oldEv).id)

        val stored = db.getProfileEvent(pub)
        assertNotNull(stored)
        assertEquals(newEv.id, stored!!.id)
        assertEquals(1, db.getAllProfiles().size)
    }

    @Test
    fun sqlitePostCacheStoresAndOrdersNewestFirst() {
        val db = FeedDatabase.getInstance(app)
        val (priv, pub) = NostrKeyCrypto.generateKeyPair()

        val ev1 = NostrEvent.createTextNote("first", pub, priv, createdAt = 1_700_000_010)
        val ev2 = NostrEvent.createTextNote("second", pub, priv, createdAt = 1_700_000_020)

        db.putPost(FeedPost(ev1.id, pub, ev1.createdAt, ev1.content), ev1)
        db.putPost(FeedPost(ev2.id, pub, ev2.createdAt, ev2.content), ev2)

        val posts = db.getCachedPosts()
        assertEquals(listOf(ev2.id, ev1.id), posts.map { it.id })
    }

    @Test
    fun outboxQueuesTracksRelayOkAndSupersedesOlderProfileMetadata() {
        val db = FeedDatabase.getInstance(app)
        val (priv, pub) = NostrKeyCrypto.generateKeyPair()

        val profile1 = NostrEvent.createMetadata("""{"name":"v1"}""", pub, priv, createdAt = 1_700_000_001)
        val profile2 = NostrEvent.createMetadata("""{"name":"v2"}""", pub, priv, createdAt = 1_700_000_002)

        db.enqueuePublish(profile1)
        db.enqueuePublish(profile2)

        val pending = db.getPendingPublishes(pub)
        assertEquals(1, pending.size)
        assertEquals(profile2.id, pending.single().event.id)

        assertEquals(0, db.recordRelayOk(profile2.id, "wss://r1.example", false, "rate limited"))
        assertTrue(db.getPendingPublishes(pub).single().lastError!!.contains("rate limited"))

        assertEquals(1, db.recordRelayOk(profile2.id, "wss://r1.example", true, null))
        assertEquals(1, db.recordRelayOk(profile2.id, "wss://r1.example", true, null))
        assertEquals(setOf("wss://r1.example"), db.getPendingPublishes(pub).single().acceptedRelays)

        assertEquals(2, db.recordRelayOk(profile2.id, "wss://r2.example", true, null))
        assertTrue(db.getPendingPublishes(pub).isEmpty())
    }

    @Test
    fun android12PlusDoesNotRequestLocationOrBackgroundLocation() {
        val required = PermissionController.requiredBlePermissions(31)
        assertFalse(Manifest.permission.ACCESS_FINE_LOCATION in required)
        assertFalse(Manifest.permission.ACCESS_COARSE_LOCATION in required)
        assertFalse(Manifest.permission.ACCESS_BACKGROUND_LOCATION in required)
    }

    @Test
    @Config(sdk = [29])
    fun android10StillRequestsForegroundLocationForLegacyBleScan() {
        val required = PermissionController.requiredBlePermissions(29)
        assertTrue(Manifest.permission.ACCESS_FINE_LOCATION in required)
        assertFalse(Manifest.permission.ACCESS_BACKGROUND_LOCATION in required)
    }

    @Test
    fun profileFetchFailureRecognizesEoseVsNetworkFailure() {
        assertTrue(ProfileFetch(event = null, versionsSeen = 0, relaysConnected = 0, eoseReceived = 0).failed)
        assertFalse(ProfileFetch(event = null, versionsSeen = 0, relaysConnected = 0, eoseReceived = 1).failed)
        assertFalse(ProfileFetch(event = null, versionsSeen = 0, relaysConnected = 1, eoseReceived = 0).failed)
    }
}
