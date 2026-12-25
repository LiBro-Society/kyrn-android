package app.kyrn.nostr

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DmRecipientsPqTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val accountA = "a".repeat(64)
    private val accountB = "b".repeat(64)
    private val contact = "c".repeat(64)
    private val key = ByteArray(PqKeys.PUBLIC_KEY_BYTES) { 7 }
    private var current: String? = accountA

    @Before
    fun setUp() {
        DmRecipients.accountSource = { current }
        PqPins.accountSource = { current }
        DmRecipients.wipe(context)
        PqPins.wipe(context)
    }

    @After
    fun tearDown() {
        DmRecipients.wipe(context)
        PqPins.wipe(context)
        DmRecipients.accountSource = { app.kyrn.feed.FeedAccount.state.value.publicKeyHex }
        PqPins.accountSource = { app.kyrn.feed.FeedAccount.state.value.publicKeyHex }
    }

    @Test
    fun noPinIsNotAppPq() {
        assertEquals(DmRecipientKind.UNKNOWN, DmRecipients.cachedKind(context, contact))
    }

    @Test
    fun pinnedContactIsAppPqAndGetsAppPackets() {
        PqPins.apply(context, accountA, contact, PqPrekey.Result.Accepted(key, 100, "1".repeat(64)), 1_000L)
        val kind = DmRecipients.cachedKind(context, contact)
        assertEquals(DmRecipientKind.APP_PQ, kind)
        assertTrue(kind.getsAppPackets)
    }

    @Test
    fun cachedKindReadsMemoryNotTheDatabase() {
        PqPins.apply(context, accountA, contact, PqPrekey.Result.Accepted(key, 100, "1".repeat(64)), 1_000L)
        assertEquals(DmRecipientKind.APP_PQ, DmRecipients.cachedKind(context, contact))
        SQLiteDatabase.openDatabase(context.getDatabasePath(PqPins.DB_NAME).path, null, SQLiteDatabase.OPEN_READWRITE)
            .use { it.execSQL("DELETE FROM pq_pins") }
        repeat(1_000) { assertEquals(DmRecipientKind.APP_PQ, DmRecipients.cachedKind(context, contact)) }
    }

    @Test
    fun otherAccountDoesNotSeeThePin() {
        PqPins.apply(context, accountA, contact, PqPrekey.Result.Accepted(key, 100, "1".repeat(64)), 1_000L)
        current = accountB
        assertEquals(DmRecipientKind.UNKNOWN, DmRecipients.cachedKind(context, contact))
        current = accountA
        assertEquals(DmRecipientKind.APP_PQ, DmRecipients.cachedKind(context, contact))
    }

    @Test
    fun wipeDropsAppPq() {
        PqPins.apply(context, accountA, contact, PqPrekey.Result.Accepted(key, 100, "1".repeat(64)), 1_000L)
        assertEquals(DmRecipientKind.APP_PQ, DmRecipients.cachedKind(context, contact))
        PqPins.wipe(context)
        assertEquals(DmRecipientKind.UNKNOWN, DmRecipients.cachedKind(context, contact))
    }

    private val inboxFound = DmInboxLookup.Found(listOf("wss://relay.example.com"), "2".repeat(64))
    private val prekeyFound = PqPrekeyLookup.Found(PqPrekey.Result.Accepted(key, 100, "1".repeat(64)))

    private fun resetFetchers() {
        DmRecipients.inboxFetcher = { c, k -> app.kyrn.feed.FeedNetwork.fetchDmInboxRelays(c, k) }
        DmRecipients.prekeyFetcher = { c, k -> app.kyrn.feed.FeedNetwork.fetchPqPrekey(c, k) }
    }

    @Test
    fun refreshPinsTheFetchedPrekey() {
        DmRecipients.inboxFetcher = { _, _ -> inboxFound }
        DmRecipients.prekeyFetcher = { _, _ -> prekeyFound }
        try {
            val entry = runBlocking { DmRecipients.entryForSend(context, contact, allowFetch = true) }
            assertEquals(DmRecipientKind.APP_PQ, entry.kind)
            assertTrue(PqPins.hasPin(context, accountA, contact))
        } finally {
            resetFetchers()
        }
    }

    @Test
    fun wipeDuringFetchLeavesNoPinAndNoEntry() {
        DmRecipients.inboxFetcher = { c, _ ->
            DmRecipients.wipe(c)
            PqPins.wipe(c)
            current = null
            inboxFound
        }
        DmRecipients.prekeyFetcher = { _, _ -> prekeyFound }
        try {
            runBlocking { DmRecipients.entryForSend(context, contact, allowFetch = true) }
            current = accountA
            assertFalse(PqPins.hasPin(context, accountA, contact))
            assertEquals(DmRecipientKind.UNKNOWN, DmRecipients.cachedKind(context, contact))
        } finally {
            resetFetchers()
        }
    }

    @Test
    fun accountChangeDuringFetchLeavesNoPinAndNoEntry() {
        DmRecipients.inboxFetcher = { _, _ ->
            current = accountB
            inboxFound
        }
        DmRecipients.prekeyFetcher = { _, _ ->
            kotlinx.coroutines.delay(50)
            prekeyFound
        }
        try {
            runBlocking { DmRecipients.entryForSend(context, contact, allowFetch = true) }
            assertFalse(PqPins.hasPin(context, accountB, contact))
            current = accountA
            assertFalse(PqPins.hasPin(context, accountA, contact))
            assertEquals(DmRecipientKind.UNKNOWN, DmRecipients.cachedKind(context, contact))
        } finally {
            resetFetchers()
        }
    }
}
