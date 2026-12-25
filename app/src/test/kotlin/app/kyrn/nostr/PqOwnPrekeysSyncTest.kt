package app.kyrn.nostr

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PqOwnPrekeysSyncTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val account = "a".repeat(64)
    private val ourKey = ByteArray(PqKeys.PUBLIC_KEY_BYTES) { 3 }
    private val otherKey = ByteArray(PqKeys.PUBLIC_KEY_BYTES) { 4 }
    private val now = 1_800_000_000L
    private var current: String? = account
    private val sent = mutableListOf<String>()
    private val signedAt = mutableListOf<Int>()

    private fun foundOther() = PqPrekeyLookup.Found(PqPrekey.Result.Accepted(otherKey.copyOf(), now - 60, "1".repeat(64)))

    private fun sync(lookup: PqPrekeyLookup, takeOver: Boolean, signOk: Boolean = true) = runBlocking {
        PqOwnPrekeys.syncOwn(
            context, account, ourKey, lookup, now, takeOver,
            sign = { createdAt -> signedAt.add(createdAt); if (signOk) "event-$createdAt" else null },
            send = { sent.add(it) }
        )
    }

    @Before
    fun setUp() {
        PqOwnPrekeys.accountSource = { current }
        PqOwnPrekeys.wipe(context)
    }

    @After
    fun tearDown() {
        PqOwnPrekeys.wipe(context)
        PqOwnPrekeys.accountSource = { app.kyrn.feed.FeedAccount.state.value.publicKeyHex }
    }

    @Test
    fun foreignKeyWithoutTakeOverMarksOwnedElsewhereAndPublishesNothing() {
        assertEquals(PqOwnPrekeys.Outcome.OWNED_ELSEWHERE, sync(foundOther(), takeOver = false))
        assertTrue(PqOwnPrekeys.isOwnedElsewhere(context))
        assertTrue(sent.isEmpty())
        assertTrue(signedAt.isEmpty())
    }

    @Test
    fun takeOverPublishesAndClearsTheFlag() {
        sync(foundOther(), takeOver = false)
        assertTrue(PqOwnPrekeys.isOwnedElsewhere(context))
        val before = PqOwnPrekeys.changes.value
        assertEquals(PqOwnPrekeys.Outcome.PUBLISHED, sync(foundOther(), takeOver = true))
        assertEquals(listOf("event-$now"), sent)
        assertFalse(PqOwnPrekeys.isOwnedElsewhere(context))
        assertTrue(PqPrekeyLogic.keySha256(ourKey) in PqOwnPrekeys.publishedKeys(context, account))
        assertTrue(PqOwnPrekeys.changes.value > before)
    }

    @Test
    fun takeOverThatFailsToSignKeepsTheFlag() {
        sync(foundOther(), takeOver = false)
        assertEquals(PqOwnPrekeys.Outcome.NOT_PUBLISHED, sync(foundOther(), takeOver = true, signOk = false))
        assertTrue(sent.isEmpty())
        assertTrue(PqOwnPrekeys.isOwnedElsewhere(context))
        assertTrue(PqOwnPrekeys.publishedKeys(context, account).isEmpty())
    }

    @Test
    fun takeOverWithRelaysSilentDoesNothing() {
        sync(foundOther(), takeOver = false)
        assertEquals(PqOwnPrekeys.Outcome.RETRY, sync(PqPrekeyLookup.Failed, takeOver = true))
        assertTrue(sent.isEmpty())
        assertTrue(PqOwnPrekeys.isOwnedElsewhere(context))
    }

    @Test
    fun accountSwitchedBeforeSendPublishesNothing() {
        val outcome = runBlocking {
            PqOwnPrekeys.syncOwn(
                context, account, ourKey, foundOther(), now, true,
                sign = { createdAt -> current = "b".repeat(64); "event-$createdAt" },
                send = { sent.add(it) }
            )
        }
        assertEquals(PqOwnPrekeys.Outcome.NOT_PUBLISHED, outcome)
        assertTrue(sent.isEmpty())
    }

    @Test
    fun ourKeyOnRelaysIsKeptAndRecorded() {
        val found = PqPrekeyLookup.Found(PqPrekey.Result.Accepted(ourKey.copyOf(), now - 60, "1".repeat(64)))
        assertEquals(PqOwnPrekeys.Outcome.KEPT, sync(found, takeOver = false))
        assertTrue(sent.isEmpty())
        assertFalse(PqOwnPrekeys.isOwnedElsewhere(context))
        assertTrue(PqPrekeyLogic.keySha256(ourKey) in PqOwnPrekeys.publishedKeys(context, account))
    }

    @Test
    fun noneOnRelaysPublishes() {
        assertEquals(PqOwnPrekeys.Outcome.PUBLISHED, sync(PqPrekeyLookup.None, takeOver = false))
        assertEquals(listOf("event-$now"), sent)
    }

    @Test
    fun nudgeStateFollowsTheAccount() {
        sync(foundOther(), takeOver = false)
        assertTrue(PqOwnPrekeys.isOwnedElsewhere(context))
        current = "b".repeat(64)
        assertFalse(PqOwnPrekeys.isOwnedElsewhere(context))
        current = account
        assertTrue(PqOwnPrekeys.isOwnedElsewhere(context))
        PqOwnPrekeys.wipe(context)
        assertFalse(PqOwnPrekeys.isOwnedElsewhere(context))
    }

    @Test
    fun relayHeldKeyFollowsWhatRelaysHold() {
        assertNull(PqOwnPrekeys.relayHeldKey(account))
        sync(PqPrekeyLookup.Failed, takeOver = false)
        assertNull(PqOwnPrekeys.relayHeldKey(account))
        sync(foundOther(), takeOver = false)
        assertArrayEquals(otherKey, PqOwnPrekeys.relayHeldKey(account))
        assertNull(PqOwnPrekeys.relayHeldKey("b".repeat(64)))
        sync(foundOther(), takeOver = true)
        assertArrayEquals(ourKey, PqOwnPrekeys.relayHeldKey(account.uppercase()))
        PqOwnPrekeys.wipe(context)
        assertNull(PqOwnPrekeys.relayHeldKey(account))
        sync(PqPrekeyLookup.Found(PqPrekey.Result.Accepted(ourKey.copyOf(), now - 60, "2".repeat(64))), takeOver = false)
        assertArrayEquals(ourKey, PqOwnPrekeys.relayHeldKey(account))
    }

    @Test
    fun relayHeldKeyPersistsAcrossRestartAndRespectsCurrentAccountGuard() {
        sync(foundOther(), takeOver = false)
        PqOwnPrekeys.clearMemoryForTests()
        assertArrayEquals(otherKey, PqOwnPrekeys.relayHeldKey(context, account))

        PqOwnPrekeys.wipe(context)
        current = "b".repeat(64)
        assertEquals(PqOwnPrekeys.Outcome.NOT_PUBLISHED, sync(foundOther(), takeOver = false))
        assertNull(PqOwnPrekeys.relayHeldKey(context, account))
        assertEquals(
            PqOwnPrekeys.Outcome.NOT_PUBLISHED,
            sync(PqPrekeyLookup.Found(PqPrekey.Result.Accepted(ourKey.copyOf(), now - 60, "2".repeat(64))), takeOver = false)
        )
        assertNull(PqOwnPrekeys.relayHeldKey(context, account))
    }

    @Test
    fun corruptPersistedRelayHeldReportsErrorInsteadOfAbsent() {
        assertEquals(PqOwnPrekeys.RelayHeldLookup.Absent, PqOwnPrekeys.lookupRelayHeld(context, account))
        context.getSharedPreferences("pq_own_prekeys", Context.MODE_PRIVATE).edit()
            .putString("relay_held_$account", "!!!not-valid-base64!!!")
            .commit()
        PqOwnPrekeys.clearMemoryForTests()
        assertEquals(PqOwnPrekeys.RelayHeldLookup.Error, PqOwnPrekeys.lookupRelayHeld(context, account))
    }

    @Test
    fun clearOtherOwnersKeepsPublishedKeysAndResetsElsewhereForRestoredAccount() {
        val otherAccount = "b".repeat(64)
        sync(PqPrekeyLookup.None, takeOver = false)
        PqOwnPrekeys.markOwnedElsewhere(context, account)
        current = otherAccount
        runBlocking {
            PqOwnPrekeys.syncOwn(
                context, otherAccount, otherKey, PqPrekeyLookup.None, now, false,
                sign = { "ev-$it" }, send = {}
            )
        }
        current = account

        PqOwnPrekeys.clearOtherOwners(context, account)

        assertTrue(PqPrekeyLogic.keySha256(ourKey) in PqOwnPrekeys.publishedKeys(context, account))
        assertFalse(PqOwnPrekeys.isOwnedElsewhere(context, account))
        assertNull(PqOwnPrekeys.relayHeldKey(context, account))
        assertTrue(PqOwnPrekeys.publishedKeys(context, otherAccount).isEmpty())
    }
}
