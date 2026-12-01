package com.bitchat.android.courier

import android.os.Build
import com.bitchat.android.feed.FeedDatabase
import com.bitchat.android.protocol.CourierEnvelope
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.P], manifest = Config.NONE)
class CourierStoreAndPolicyTest {

    private var nowMs = 1_800_000_000_000L
    private lateinit var db: CourierDatabase
    private lateinit var store: CourierStore

    @Before
    fun setup() {
        val ctx = RuntimeEnvironment.getApplication()
        CourierDatabase.resetForTests()
        db = CourierDatabase(ctx, "courier-test-${System.nanoTime()}.db")
        store = CourierStore(db, clock = { nowMs })
    }

    @After
    fun tearDown() {
        runCatching { db.destroyStorage() }
        FeedDatabase.getInstance(RuntimeEnvironment.getApplication()).wipeAll()
    }

    private fun makeEnvelope(
        tagSeed: Byte = 0x11,
        ctSeed: Byte,
        copies: Int = 4,
        expiryOffsetMs: Long = CourierEnvelope.MAX_LIFETIME_MS
    ): CourierEnvelope = CourierEnvelope(
        recipientTag = ByteArray(16) { tagSeed },
        expiry = (nowMs + expiryOffsetMs).toULong(),
        ciphertext = ByteArray(64) { ctSeed },
        copies = copies
    )

    @Test
    fun `enforces 40 total 20 verified 5 per favorite 2 per verified and protects favorite mail`() {
        // Fill 25 favorite envelopes (5 each from 5 depositors).
        for (dep in 0 until 5) {
            val depKey = ByteArray(32) { (0x10 + dep).toByte() }
            for (i in 0 until 5) {
                assertTrue(
                    store.deposit(
                        makeEnvelope(ctSeed = (dep * 10 + i + 1).toByte()),
                        depKey,
                        CourierDepositTier.FAVORITE,
                        nowMs
                    )
                )
            }
            // 6th per favorite depositor rejected.
            assertFalse(
                store.deposit(
                    makeEnvelope(ctSeed = (dep * 10 + 9).toByte()),
                    depKey,
                    CourierDepositTier.FAVORITE,
                    nowMs
                )
            )
        }
        assertEquals(25, store.carriedCount.value)

        // Fill up to 40 total with verified-tier depositors (max 2 each).
        for (v in 0 until 10) {
            val vKey = ByteArray(32) { (0x50 + v).toByte() }
            for (i in 0 until 2) {
                val ok = store.deposit(
                    makeEnvelope(ctSeed = (0x80 + v * 3 + i).toByte()),
                    vKey,
                    CourierDepositTier.VERIFIED,
                    nowMs
                )
                assertTrue(ok)
            }
            // 3rd per verified depositor rejected even below 40/20 cap.
            if (store.carriedCount.value < CourierStore.MAX_ENVELOPES) {
                assertFalse(
                    store.deposit(
                        makeEnvelope(ctSeed = (0x80 + v * 3 + 2).toByte()),
                        vKey,
                        CourierDepositTier.VERIFIED,
                        nowMs
                    )
                )
            }
        }
        assertEquals(CourierStore.MAX_ENVELOPES, store.carriedCount.value)

        // Reject verified deposit if total verified pool would exceed 20.
        val separateDb = CourierDatabase(RuntimeEnvironment.getApplication(), "courier-vcap-${System.nanoTime()}.db")
        val verifiedOnlyStore = CourierStore(separateDb, clock = { nowMs })
        try {
            for (v in 0 until 10) {
                val vk = ByteArray(32) { (0x90 + v).toByte() }
                assertTrue(verifiedOnlyStore.deposit(makeEnvelope(ctSeed = (v * 2 + 1).toByte()), vk, CourierDepositTier.VERIFIED))
                assertTrue(verifiedOnlyStore.deposit(makeEnvelope(ctSeed = (v * 2 + 2).toByte()), vk, CourierDepositTier.VERIFIED))
            }
            assertEquals(20, verifiedOnlyStore.carriedCount.value)
            assertFalse(
                verifiedOnlyStore.deposit(
                    makeEnvelope(ctSeed = 0x7E),
                    ByteArray(32) { 0xEE.toByte() },
                    CourierDepositTier.VERIFIED
                )
            )
        } finally {
            separateDb.destroyStorage()
        }
    }

    @Test
    fun `verified mail never evicts favorite mail when store only holds favorite envelopes`() {
        for (dep in 0 until 8) {
            val depKey = ByteArray(32) { (0x01 + dep).toByte() }
            for (i in 0 until 5) {
                assertTrue(
                    store.deposit(
                        makeEnvelope(ctSeed = (dep * 5 + i + 1).toByte()),
                        depKey,
                        CourierDepositTier.FAVORITE
                    )
                )
            }
        }
        assertEquals(40, store.carriedCount.value)
        assertFalse(
            store.deposit(
                makeEnvelope(ctSeed = 0xFE.toByte()),
                ByteArray(32) { 0x77 },
                CourierDepositTier.VERIFIED
            )
        )
    }

    @Test
    fun `binary spray splits copy budget and direct handover retires only accepted envelopes`() {
        val depositor = ByteArray(32) { 0x11 }
        val recipient = ByteArray(32) { 0x22 }
        val courierA = ByteArray(32) { 0x33 }
        val courierB = ByteArray(32) { 0x44 }

        val recipientTag = CourierEnvelope.recipientTag(recipient, CourierEnvelope.epochDay(nowMs))
        val envelope = CourierEnvelope(
            recipientTag = recipientTag,
            expiry = (nowMs + CourierEnvelope.MAX_LIFETIME_MS).toULong(),
            ciphertext = ByteArray(48) { 0x55 },
            copies = 4
        )
        assertTrue(store.deposit(envelope, depositor, CourierDepositTier.FAVORITE, nowMs))

        // Spray to courierA fails transport -> budget stays 4, retry still eligible.
        assertEquals(0, store.transferSprayCopies(courierA, nowMs) { false })
        // Succeeds -> splits 4 -> 2 local + 2 sent to courierA.
        val sprayedToA = mutableListOf<CourierEnvelope>()
        assertEquals(1, store.transferSprayCopies(courierA, nowMs) { sprayedToA.add(it); true })
        assertEquals(2, sprayedToA.single().copies)
        assertEquals(2, store.snapshotEnvelopes(nowMs).single().copies)

        // Repeat encounter with courierA does not re-spray.
        assertEquals(0, store.transferSprayCopies(courierA, nowMs) { true })
        // Depositor and recipient are skipped for spray.
        assertEquals(0, store.transferSprayCopies(depositor, nowMs) { true })
        assertEquals(0, store.transferSprayCopies(recipient, nowMs) { true })

        // CourierB receives remaining split (2 -> 1).
        val sprayedToB = mutableListOf<CourierEnvelope>()
        assertEquals(1, store.transferSprayCopies(courierB, nowMs) { sprayedToB.add(it); true })
        assertEquals(1, sprayedToB.single().copies)
        assertEquals(1, store.snapshotEnvelopes(nowMs).single().copies)

        // Speculative remote handover sends copies = 1 without retiring carried mail.
        val remote = store.envelopesForRemoteHandover(recipient, cooldownMs = 60_000L, nowMs = nowMs)
        assertEquals(1, remote.size)
        assertEquals(1, store.carriedCount.value)
        assertTrue(store.envelopesForRemoteHandover(recipient, cooldownMs = 60_000L, nowMs = nowMs + 10_000L).isEmpty())

        // Direct handover keeps mail when send fails, retires when accepted.
        assertEquals(0, store.handoverEnvelopes(recipient, nowMs) { false })
        assertEquals(1, store.carriedCount.value)
        assertEquals(1, store.handoverEnvelopes(recipient, nowMs) { true })
        assertEquals(0, store.carriedCount.value)
    }

    @Test
    fun `trust tier classifies mutual favorite mutual Nostr follow verified nearby and rejects strangers`() {
        val ctx = RuntimeEnvironment.getApplication()
        val feedDb = FeedDatabase.getInstance(ctx)
        feedDb.wipeAll()

        val noiseKey = ByteArray(32) { 0x66 }
        val ownNostrHex = "1".repeat(64)
        val peerNostrHex = "2".repeat(64)

        // Neither favorite, mutual Nostr follow, nor verified nearby -> rejected.
        assertNull(
            CourierDepositPolicy.classifyTier(
                depositorNoiseKey = noiseKey,
                boundNostrPubkeyHex = peerNostrHex,
                favoriteNostrPubkeyBech32 = null,
                isVerifiedNearby = false,
                isMutualFavorite = { false },
                isMutualNostrFollow = { feedDb.isMutualFollow(it) }
            )
        )

        // Direct verified nearby -> VERIFIED tier.
        assertEquals(
            CourierDepositTier.VERIFIED,
            CourierDepositPolicy.classifyTier(
                depositorNoiseKey = noiseKey,
                boundNostrPubkeyHex = null,
                favoriteNostrPubkeyBech32 = null,
                isVerifiedNearby = true,
                isMutualFavorite = { false },
                isMutualNostrFollow = { false }
            )
        )

        // One-way Nostr follow (we follow them, they don't follow us) without verified nearby -> rejected!
        feedDb.addFollow(peerNostrHex)
        assertNull(
            CourierDepositPolicy.classifyTier(
                depositorNoiseKey = noiseKey,
                boundNostrPubkeyHex = peerNostrHex,
                favoriteNostrPubkeyBech32 = null,
                isVerifiedNearby = false,
                isMutualFavorite = { false },
                isMutualNostrFollow = { feedDb.isMutualFollow(it) }
            )
        )

        // Mutual Nostr follow (kind-3 from peer includes ownNostrHex) -> FAVORITE tier!
        feedDb.recordContactListFollowCheck(peerNostrHex, listOf(ownNostrHex), ownNostrHex)
        assertEquals(
            CourierDepositTier.FAVORITE,
            CourierDepositPolicy.classifyTier(
                depositorNoiseKey = noiseKey,
                boundNostrPubkeyHex = peerNostrHex,
                favoriteNostrPubkeyBech32 = null,
                isVerifiedNearby = true,
                isMutualFavorite = { false },
                isMutualNostrFollow = { feedDb.isMutualFollow(it) }
            )
        )
    }
}
