package app.kyrn.nostr

import android.content.Context
import androidx.test.core.app.ApplicationProvider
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
class PqOwnPrekeysTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val accountA = "a".repeat(64)
    private val accountB = "b".repeat(64)
    private val hash1 = "1".repeat(64)
    private val hash2 = "2".repeat(64)
    private var current: String? = accountA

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
    fun recordsKeysPerAccount() {
        PqOwnPrekeys.recordOwnKey(context, accountA, hash1)
        current = accountB
        PqOwnPrekeys.recordOwnKey(context, accountB, hash2)
        assertEquals(setOf(hash1), PqOwnPrekeys.publishedKeys(context, accountA))
        assertEquals(setOf(hash2), PqOwnPrekeys.publishedKeys(context, accountB))
    }

    @Test
    fun ignoresWritesForOtherAccount() {
        PqOwnPrekeys.recordOwnKey(context, accountB, hash1)
        PqOwnPrekeys.markOwnedElsewhere(context, accountB)
        assertTrue(PqOwnPrekeys.publishedKeys(context, accountB).isEmpty())
        current = accountB
        assertFalse(PqOwnPrekeys.isOwnedElsewhere(context))
    }

    @Test
    fun elsewhereClearedByOwnKey() {
        PqOwnPrekeys.markOwnedElsewhere(context, accountA)
        assertTrue(PqOwnPrekeys.isOwnedElsewhere(context))
        current = accountB
        assertFalse(PqOwnPrekeys.isOwnedElsewhere(context))
        current = accountA
        PqOwnPrekeys.recordOwnKey(context, accountA, hash1)
        assertFalse(PqOwnPrekeys.isOwnedElsewhere(context))
    }

    @Test
    fun keepsAtMostEightKeys() {
        val hashes = (0 until 10).map { i -> i.toString().repeat(64) }
        hashes.forEach { PqOwnPrekeys.recordOwnKey(context, accountA, it) }
        assertEquals(hashes.takeLast(8).toSet(), PqOwnPrekeys.publishedKeys(context, accountA))
    }

    @Test
    fun wipeRemovesEverything() {
        PqOwnPrekeys.recordOwnKey(context, accountA, hash1)
        PqOwnPrekeys.markOwnedElsewhere(context, accountA)
        PqOwnPrekeys.wipe(context)
        assertTrue(PqOwnPrekeys.publishedKeys(context, accountA).isEmpty())
        assertFalse(PqOwnPrekeys.isOwnedElsewhere(context))
    }
}
