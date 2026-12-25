package app.kyrn.nostr

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PqPinsTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val accountA = "a".repeat(64)
    private val accountB = "b".repeat(64)
    private val contact = "c".repeat(64)
    private val keyA = ByteArray(PqKeys.PUBLIC_KEY_BYTES) { 1 }
    private val keyB = ByteArray(PqKeys.PUBLIC_KEY_BYTES) { 2 }
    private val id = "1".repeat(64)
    private var current: String? = accountA

    private fun found(key: ByteArray, createdAt: Long) = PqPrekey.Result.Accepted(key.copyOf(), createdAt, id)

    private fun rawDb(): SQLiteDatabase =
        SQLiteDatabase.openDatabase(context.getDatabasePath(PqPins.DB_NAME).path, null, SQLiteDatabase.OPEN_READWRITE)

    @Before
    fun setUp() {
        PqPins.accountSource = { current }
        PqPins.wipe(context)
    }

    @After
    fun tearDown() {
        PqPins.wipe(context)
        PqPins.accountSource = { app.kyrn.feed.FeedAccount.state.value.publicKeyHex }
    }

    @Test
    fun createsSchemaVersionOne() {
        PqPins.apply(context, accountA, contact, found(keyA, 100), 1_000L)
        rawDb().use { db ->
            assertEquals(PqPins.DB_VERSION, db.version)
            val cols = db.rawQuery("PRAGMA table_info(pq_pins)", null).use { c ->
                buildList { while (c.moveToNext()) add(c.getString(1)) }
            }
            assertEquals(
                listOf(
                    "account_pubkey", "contact_pubkey", "mlkem_pk_sha256", "mlkem_pk", "key_created_at",
                    "key_event_id", "first_seen", "last_changed"
                ),
                cols
            )
        }
    }

    @Test
    fun firstPinIsStoredAndReopenKeepsIt() {
        assertTrue(PqPins.apply(context, accountA, contact, found(keyA, 100), 1_000L) is PqPinLogic.Decision.First)
        assertTrue(PqPins.hasPin(context, accountA, contact))
        PqPins.closeForTests()
        val pin = PqPins.pin(context, accountA, contact)!!
        assertTrue(pin.publicKey.contentEquals(keyA))
        assertEquals(100L, pin.keyCreatedAt)
        assertTrue(PqPins.hasPin(context, accountA, contact))
        assertTrue(PqPins.keyChanges(context, accountA, contact).isEmpty())
    }

    @Test
    fun newerDifferentKeyChangesPinAndAddsOneNotice() {
        PqPins.apply(context, accountA, contact, found(keyA, 100), 1_000L)
        val d = PqPins.apply(context, accountA, contact, found(keyB, 200), 2_000L)
        assertTrue(d is PqPinLogic.Decision.Change)
        assertTrue(PqPins.pin(context, accountA, contact)!!.publicKey.contentEquals(keyB))
        assertEquals(listOf(2_000L), PqPins.keyChanges(context, accountA, contact))
    }

    @Test
    fun olderOrSameKeyNeverReplacesAndAddsNoNotice() {
        PqPins.apply(context, accountA, contact, found(keyA, 100), 1_000L)
        assertSame(PqPinLogic.Decision.Ignore, PqPins.apply(context, accountA, contact, found(keyB, 99), 2_000L))
        assertSame(PqPinLogic.Decision.Ignore, PqPins.apply(context, accountA, contact, found(keyB, 100), 2_000L))
        assertTrue(PqPins.apply(context, accountA, contact, found(keyA, 150), 2_000L) is PqPinLogic.Decision.Refresh)
        val pin = PqPins.pin(context, accountA, contact)!!
        assertTrue(pin.publicKey.contentEquals(keyA))
        assertEquals(150L, pin.keyCreatedAt)
        assertTrue(PqPins.keyChanges(context, accountA, contact).isEmpty())
    }

    @Test
    fun noticeIsInTheSameTransactionAsTheChange() {
        PqPins.apply(context, accountA, contact, found(keyA, 100), 1_000L)
        rawDb().use { it.execSQL("DROP TABLE pq_key_notices") }
        assertSame(PqPinLogic.Decision.Ignore, PqPins.apply(context, accountA, contact, found(keyB, 200), 2_000L))
        val pin = PqPins.pin(context, accountA, contact)!!
        assertTrue(pin.publicKey.contentEquals(keyA))
        assertEquals(100L, pin.keyCreatedAt)
    }

    @Test
    fun noticesAreCappedPerContact() {
        PqPins.apply(context, accountA, contact, found(keyA, 100), 1_000L)
        val total = PqPins.MAX_NOTICES_PER_CONTACT + 5
        for (i in 1..total) {
            val key = if (i % 2 == 0) keyA else keyB
            assertTrue(PqPins.apply(context, accountA, contact, found(key, 100L + i), 1_000L + i) is PqPinLogic.Decision.Change)
        }
        val changes = PqPins.keyChanges(context, accountA, contact)
        assertEquals(PqPins.MAX_NOTICES_PER_CONTACT, changes.size)
        assertEquals(1_000L + total, changes.last())
        assertEquals(1_000L + total - PqPins.MAX_NOTICES_PER_CONTACT + 1, changes.first())
    }

    @Test
    fun accountsAreKeptApart() {
        PqPins.apply(context, accountA, contact, found(keyA, 100), 1_000L)
        PqPins.apply(context, accountA, contact, found(keyB, 200), 2_000L)
        assertFalse(PqPins.hasPin(context, accountB, contact))
        assertNull(PqPins.pin(context, accountB, contact))
        assertTrue(PqPins.keyChanges(context, accountB, contact).isEmpty())
        current = accountB
        assertNull(PqPins.pinnedKey(context, contact))
        assertTrue(PqPins.apply(context, accountB, contact, found(keyA, 50), 3_000L) is PqPinLogic.Decision.First)
        assertTrue(PqPins.pinnedKey(context, contact)!!.contentEquals(keyA))
        current = accountA
        assertTrue(PqPins.pinnedKey(context, contact)!!.contentEquals(keyB))
        assertTrue(PqPins.hasPin(context, accountA, contact))
    }

    @Test
    fun hasPinReadsMemoryAfterFirstLoad() {
        PqPins.apply(context, accountA, contact, found(keyA, 100), 1_000L)
        assertTrue(PqPins.hasPin(context, accountA, contact))
        rawDb().use { it.execSQL("DELETE FROM pq_pins") }
        assertTrue(PqPins.hasPin(context, accountA, contact))
        PqPins.closeForTests()
        assertFalse(PqPins.hasPin(context, accountA, contact))
    }

    @Test
    fun wipeDeletesTheDatabaseAndMemory() {
        PqPins.apply(context, accountA, contact, found(keyA, 100), 1_000L)
        PqPins.apply(context, accountA, contact, found(keyB, 200), 2_000L)
        assertTrue(PqPins.hasPin(context, accountA, contact))
        PqPins.wipe(context)
        assertFalse(context.getDatabasePath(PqPins.DB_NAME).exists())
        assertFalse(PqPins.hasPin(context, accountA, contact))
        assertNull(PqPins.pin(context, accountA, contact))
        assertTrue(PqPins.keyChanges(context, accountA, contact).isEmpty())
    }

    @Test
    fun invalidAccountsAndSelfAreRejected() {
        for (bad in listOf("", "xyz", "A".repeat(63), "g".repeat(64))) {
            assertSame(PqPinLogic.Decision.Ignore, PqPins.apply(context, bad, contact, found(keyA, 100), 1_000L))
            assertSame(PqPinLogic.Decision.Ignore, PqPins.apply(context, accountA, bad, found(keyA, 100), 1_000L))
            assertFalse(PqPins.hasPin(context, bad, contact))
        }
        assertSame(PqPinLogic.Decision.Ignore, PqPins.apply(context, accountA, accountA, found(keyA, 100), 1_000L))
        assertFalse(PqPins.hasPin(context, accountA, accountA))
    }

    @Test
    fun changesFlowMovesOnStoreOnly() {
        val start = PqPins.changes.value
        PqPins.apply(context, accountA, contact, found(keyA, 100), 1_000L)
        val afterFirst = PqPins.changes.value
        assertTrue(afterFirst > start)
        PqPins.apply(context, accountA, contact, found(keyB, 50), 2_000L)
        assertEquals(afterFirst, PqPins.changes.value)
    }

    @Test
    fun noPinAfterWipeOrAccountChangeDuringFetch() {
        current = null
        assertSame(PqPinLogic.Decision.Ignore, PqPins.apply(context, accountA, contact, found(keyA, 100), 1_000L))
        current = accountB
        assertSame(PqPinLogic.Decision.Ignore, PqPins.apply(context, accountA, contact, found(keyA, 100), 1_000L))
        current = accountA
        assertFalse(PqPins.hasPin(context, accountA, contact))
        assertNull(PqPins.pin(context, accountA, contact))
    }

    @Test
    fun lookupGivesPinNotPinnedOrError() {
        assertSame(PqPins.PinLookup.NotPinned, PqPins.lookup(context, accountA, contact))
        PqPins.apply(context, accountA, contact, found(keyA, 100), 1_000L)
        val found = PqPins.lookup(context, accountA, contact.uppercase()) as PqPins.PinLookup.Pinned
        assertTrue(found.pin.publicKey.contentEquals(keyA))
        assertSame(PqPins.PinLookup.NotPinned, PqPins.lookup(context, accountB, contact))
        assertSame(PqPins.PinLookup.Error, PqPins.lookup(context, "zz", contact))
        assertSame(PqPins.PinLookup.Error, PqPins.lookup(context, accountA, "x"))
    }

    @Test
    fun readErrorFailsClosedAndIsNotCached() {
        PqPins.apply(context, accountA, contact, found(keyA, 100), 1_000L)
        PqPins.closeForTests()
        val path = context.getDatabasePath(PqPins.DB_NAME)
        val saved = java.io.File(path.path + ".saved")
        assertTrue(path.renameTo(saved))
        listOf("-journal", "-wal", "-shm").forEach { java.io.File(path.path + it).delete() }
        assertTrue(path.mkdirs())
        try {
            assertSame(PqPins.PinLookup.Error, PqPins.lookup(context, accountA, contact))
            assertFalse(PqPins.hasPin(context, accountA, contact))
        } finally {
            PqPins.closeForTests()
            path.delete()
            assertTrue(saved.renameTo(path))
        }
        assertTrue(PqPins.hasPin(context, accountA, contact))
        assertTrue(PqPins.lookup(context, accountA, contact) is PqPins.PinLookup.Pinned)
    }

    @Test
    fun corruptDatabaseFailsClosedWithoutSilentRecreate() {
        PqPins.apply(context, accountA, contact, found(keyA, 100), 1_000L)
        PqPins.closeForTests()
        val path = context.getDatabasePath(PqPins.DB_NAME)
        listOf("-journal", "-wal", "-shm").forEach { java.io.File(path.path + it).delete() }
        path.writeBytes(ByteArray(4096) { 0x5A.toByte() })

        assertSame(PqPins.PinLookup.Error, PqPins.lookup(context, accountA, contact))
        assertSame(PqPins.PinLookup.Error, PqPins.lookup(context, accountA, contact))
        assertFalse(PqPins.hasPin(context, accountA, contact))
        assertSame(PqPinLogic.Decision.Ignore, PqPins.apply(context, accountA, contact, found(keyB, 200), 2_000L))
        assertTrue(path.exists())

        PqPins.wipe(context)
        assertSame(PqPins.PinLookup.NotPinned, PqPins.lookup(context, accountA, contact))
    }

    @Test
    fun clearOtherOwnersPreservesRestoredAccountPinsAndNotices() {
        PqPins.apply(context, accountA, contact, found(keyA, 100), 1_000L)
        PqPins.apply(context, accountA, contact, found(keyB, 200), 2_000L)
        current = accountB
        PqPins.apply(context, accountB, contact, found(keyA, 50), 3_000L)
        current = accountA

        PqPins.clearOtherOwners(context, accountA)

        val kept = PqPins.lookup(context, accountA, contact) as PqPins.PinLookup.Pinned
        assertTrue(kept.pin.publicKey.contentEquals(keyB))
        assertEquals(listOf(2_000L), PqPins.keyChanges(context, accountA, contact))
        assertSame(PqPins.PinLookup.NotPinned, PqPins.lookup(context, accountB, contact))
        assertTrue(PqPins.keyChanges(context, accountB, contact).isEmpty())
    }
}
