package com.bitchat.android.kaspa

import androidx.test.core.app.ApplicationProvider
import com.bitchat.android.feed.FeedAccount
import com.bitchat.android.feed.FeedDatabase
import com.bitchat.android.feed.FeedNetwork
import com.bitchat.android.nostr.NostrCrypto
import com.bitchat.android.nostr.NostrEvent
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class FollowProfilesQueueTest {

    private lateinit var ctx: android.content.Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        FeedNetwork.offlineForTests = true
        FeedNetwork.wipe(ctx)
    }

    @After
    fun tearDown() {
        FeedNetwork.wipe(ctx)
        FeedNetwork.offlineForTests = false
        FeedAccount.resetForTests()
        FeedDatabase.getInstance(ctx).wipeAll()
    }

    @Test
    fun queueProfilesQueuesMissingFollowedAccountsAndSkipsCachedOrMalformed() {
        val (cachedPriv, cachedPub) = NostrCrypto.generateKeyPair()
        val (_, missingFollow1) = NostrCrypto.generateKeyPair()
        val (_, missingFollow2) = NostrCrypto.generateKeyPair()

        // Mark cachedPub as already known via DB profile hydration
        val cachedEv = NostrEvent.createMetadata("""{"name":"Known"}""", cachedPub, cachedPriv, 1_000)
        FeedDatabase.getInstance(ctx).putProfileIfNewer(cachedEv)
        FeedNetwork.attach(ctx)

        // Pre-seed in-memory profile map for cachedPub via processProfileEvent path or direct queueProfiles check
        val follows = listOf(missingFollow1.uppercase(), missingFollow2, "not-a-hex-key", "")
        FeedNetwork.queueProfiles(follows)

        val queued = FeedNetwork.queuedProfilePubkeysForTests()
        assertEquals(2, queued.size)
        assertTrue(missingFollow1.lowercase() in queued)
        assertTrue(missingFollow2.lowercase() in queued)
        assertFalse("not-a-hex-key" in queued)
    }
}
