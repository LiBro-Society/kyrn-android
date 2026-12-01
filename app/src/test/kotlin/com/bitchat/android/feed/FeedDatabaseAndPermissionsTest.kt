package com.bitchat.android.feed

import android.Manifest
import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bitchat.android.mesh.BluetoothPermissionManager
import com.bitchat.android.nostr.NostrCrypto
import com.bitchat.android.nostr.NostrEvent
import com.bitchat.android.nostr.NostrKind
import com.bitchat.android.onboarding.PermissionManager
import com.bitchat.android.onboarding.PermissionType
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
        val (priv, pub) = NostrCrypto.generateKeyPair()

        val oldEv = NostrEvent.createMetadata("""{"name":"old"}""", pub, priv, createdAt = 1_700_000_000)
        val newEv = NostrEvent.createMetadata("""{"name":"new"}""", pub, priv, createdAt = 1_700_000_100)

        assertEquals(oldEv.id, db.putProfileIfNewer(oldEv).id)
        assertEquals(newEv.id, db.putProfileIfNewer(newEv).id)
        // Inserting an older event later must never overwrite the newer cached event
        assertEquals(newEv.id, db.putProfileIfNewer(oldEv).id)

        val stored = db.getProfileEvent(pub)
        assertNotNull(stored)
        assertEquals(newEv.id, stored!!.id)
        assertEquals(1, db.getAllProfiles().size)
    }

    @Test
    fun sqlitePostCacheStoresAndOrdersNewestFirst() {
        val db = FeedDatabase.getInstance(app)
        val (priv, pub) = NostrCrypto.generateKeyPair()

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
        val (priv, pub) = NostrCrypto.generateKeyPair()

        val profile1 = NostrEvent.createMetadata("""{"name":"v1"}""", pub, priv, createdAt = 1_700_000_001)
        val profile2 = NostrEvent.createMetadata("""{"name":"v2"}""", pub, priv, createdAt = 1_700_000_002)

        db.enqueuePublish(profile1)
        db.enqueuePublish(profile2)

        // Replaceable kind-0 update supersedes earlier queued metadata
        val pending = db.getPendingPublishes(pub)
        assertEquals(1, pending.size)
        assertEquals(profile2.id, pending.single().event.id)

        // Rejected OK stores error and leaves relay count at 0
        assertEquals(0, db.recordRelayOk(profile2.id, "wss://r1.example", false, "rate limited"))
        assertTrue(db.getPendingPublishes(pub).single().lastError!!.contains("rate limited"))

        // First accepted OK leaves row queued for redundancy on remaining relays
        assertEquals(1, db.recordRelayOk(profile2.id, "wss://r1.example", true, null))
        assertEquals(1, db.recordRelayOk(profile2.id, "wss://r1.example", true, null)) // idempotent
        assertEquals(setOf("wss://r1.example"), db.getPendingPublishes(pub).single().acceptedRelays)

        // Second distinct relay acceptance retires outbox row
        assertEquals(2, db.recordRelayOk(profile2.id, "wss://r2.example", true, null))
        assertTrue(db.getPendingPublishes(pub).isEmpty())
    }

    @Test
    fun android12PlusDoesNotRequestLocationOrBackgroundLocation() {
        val pm = PermissionManager(app)
        val required = pm.getRequiredPermissions()
        assertFalse(Manifest.permission.ACCESS_FINE_LOCATION in required)
        assertFalse(Manifest.permission.ACCESS_COARSE_LOCATION in required)
        assertFalse(Manifest.permission.ACCESS_BACKGROUND_LOCATION in required)
        assertFalse(pm.needsBackgroundLocationPermission())

        val categories = pm.getCategorizedPermissions().map { it.type }
        assertFalse(PermissionType.PRECISE_LOCATION in categories)
        assertFalse(PermissionType.BACKGROUND_LOCATION in categories)

        // Constructor smoke check on BluetoothPermissionManager
        val bpm = BluetoothPermissionManager(app)
        assertNotNull(bpm)
    }

    @Test
    @Config(sdk = [29])
    fun android10StillRequestsForegroundLocationForLegacyBleScan() {
        val pm = PermissionManager(app)
        val required = pm.getRequiredPermissions()
        assertTrue(Manifest.permission.ACCESS_FINE_LOCATION in required)
        assertTrue(Manifest.permission.ACCESS_COARSE_LOCATION in required)
        assertFalse(pm.needsBackgroundLocationPermission())
    }

    @Test
    fun profileFetchFailureRecognizesEoseVsNetworkFailure() {
        assertTrue(ProfileFetch(event = null, versionsSeen = 0, relaysConnected = 0, eoseReceived = 0).failed)
        assertFalse(ProfileFetch(event = null, versionsSeen = 0, relaysConnected = 0, eoseReceived = 1).failed)
        assertFalse(ProfileFetch(event = null, versionsSeen = 0, relaysConnected = 1, eoseReceived = 0).failed)
    }

    @Test
    @Config(sdk = [31])
    fun wifiAwareDisabledOnAndroid12Api31And32() {
        assertFalse(com.bitchat.android.wifiaware.WifiAwareSupport.isBlockedOnAndroid12(30))
        assertTrue(com.bitchat.android.wifiaware.WifiAwareSupport.isBlockedOnAndroid12(31))
        assertTrue(com.bitchat.android.wifiaware.WifiAwareSupport.isBlockedOnAndroid12(32))
        assertFalse(com.bitchat.android.wifiaware.WifiAwareSupport.isBlockedOnAndroid12(33))

        val status = com.bitchat.android.wifiaware.WifiAwareSupport.evaluate(app)
        assertFalse(status.supported)
        assertFalse(status.available)

        com.bitchat.android.wifiaware.WifiAwareController.setEnabled(true)
        assertFalse(com.bitchat.android.wifiaware.WifiAwareController.enabled.value)
    }
}
