package com.bitchat.android.courier

import com.bitchat.android.feed.PortableBackup
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalPrekeyStoreTest {

    private class InMemoryStorage : PrekeySecretStorage {
        var value: String? = null
        override fun load(): String? = value
        override fun save(serialized: String?) {
            value = serialized
        }
    }

    @Test
    fun `mints batch of 8 replenishes below 3 honors 48h grace and 30d rotation`() {
        var nowMs = 1_000_000_000L
        val storage = InMemoryStorage()
        val store = LocalPrekeyStore(storage = storage, clock = { nowMs })

        val (initial, stamp1) = store.currentBundlePrekeys()
        assertEquals(LocalPrekeyStore.BATCH_SIZE, initial.size)
        assertTrue(stamp1 > 0uL)

        // Consume 5 prekeys -> 3 remain (at threshold 3, should not replenish yet).
        for (i in 0 until 5) {
            assertTrue(store.markConsumed(initial[i].id, nowMs))
            // Second delivery for same prekey returns false during grace period.
            assertFalse(store.markConsumed(initial[i].id, nowMs + 1000L))
            assertNotNull(store.privateKey(initial[i].id, nowMs + 1000L))
        }
        assertFalse(store.replenishIfNeeded(nowMs))
        assertEquals(3, store.currentBundlePrekeys(nowMs).first.size)

        // Consume 1 more -> 2 remain (< 3 threshold) -> replenish tops back up to 8.
        nowMs += 5000L
        assertTrue(store.markConsumed(initial[5].id, nowMs))
        assertTrue(store.replenishIfNeeded(nowMs))
        val (afterReplenish, stamp2) = store.currentBundlePrekeys(nowMs)
        assertEquals(LocalPrekeyStore.BATCH_SIZE, afterReplenish.size)
        assertTrue(stamp2 > stamp1)

        // Private key survives within 48h grace and vanishes after 48h.
        assertNotNull(store.privateKey(initial[0].id, nowMs + LocalPrekeyStore.CONSUMED_GRACE_MS - 10_000L))
        assertNull(store.privateKey(initial[0].id, 1_000_000_000L + LocalPrekeyStore.CONSUMED_GRACE_MS + 1L))

        // Unconsumed keys older than 30 days prune and regenerate.
        val futureMs = nowMs + LocalPrekeyStore.UNCONSUMED_RETENTION_MS + 1_000L
        val (rotated, stamp3) = store.currentBundlePrekeys(futureMs)
        assertEquals(LocalPrekeyStore.BATCH_SIZE, rotated.size)
        assertTrue(stamp3 > stamp2)
        val initialIds = initial.map { it.id }.toSet()
        assertTrue(rotated.none { it.id in initialIds })
    }

    @Test
    fun `persisted store survives reload and wipes cleanly without appearing in backup`() {
        val storage = InMemoryStorage()
        val store1 = LocalPrekeyStore(storage = storage, clock = { 5_000_000L })
        val (batch, _) = store1.currentBundlePrekeys()
        val priv0 = store1.privateKey(batch[0].id)!!

        // Reload from storage recovers the exact private key.
        val store2 = LocalPrekeyStore(storage = storage, clock = { 5_000_000L })
        assertArrayEquals(priv0, store2.privateKey(batch[0].id))

        // Backup contains only account key + wallet seed, never prekeys.
        val backupJson = PortableBackup.encrypt(
            accountPrivateKeyHex = "a".repeat(64),
            walletSeedHex = "b".repeat(64),
            password = "strong-test-password",
            memoryPowOfTwo = 8,
            iterations = 1
        )
        assertFalse(backupJson.contains("prekey", ignoreCase = true))

        store2.wipe()
        assertNull(storage.value)
        assertNull(store2.privateKey(batch[0].id))
    }
}
