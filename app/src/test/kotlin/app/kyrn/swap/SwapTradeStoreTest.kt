package app.kyrn.swap

import androidx.test.core.app.ApplicationProvider
import app.kyrn.services.InMemoryChatStoreCipher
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
class SwapTradeStoreTest {
    private lateinit var store: SwapTradeStore
    private lateinit var dbName: String
    private val ownerA = "a".repeat(64)
    private val ownerB = "b".repeat(64)

    @Before
    fun setUp() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        dbName = "swap-test-${System.nanoTime()}.db"
        store = SwapTradeStore(ctx, databaseName = dbName, cipher = InMemoryChatStoreCipher())
    }

    @After
    fun tearDown() {
        store.wipeAll()
    }

    private fun trade(id: String, owner: String, createdAtMs: Long) = SwapTrade(
        tradeId = id,
        ownerPubkey = owner,
        provider = SwapProvider.NEAR_INTENTS,
        providerLabel = "NEAR Intents",
        sourceAsset = SwapAsset.BTC,
        destAsset = SwapAsset.USDC_BASE,
        sendAmount = "0.001",
        expectedReceiveAmount = "50",
        depositAddress = "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4",
        destinationAddress = "0x1dD9058722aBEE7Eb7c24B7270c5F88D342E2e90",
        status = SwapStatus.WAITING,
        createdAtMs = createdAtMs
    )

    @Test
    fun encryptedPerAccountIsolationStatusUpdateAndPostWipeResurrectionGuard() {
        val genBefore = SwapTradeStore.wipeGeneration()
        assertTrue(store.upsert(trade("trade-1", ownerA, 1_000L), expectedWipeGeneration = genBefore))
        assertTrue(store.upsert(trade("trade-2", ownerB, 2_000L), expectedWipeGeneration = genBefore))

        assertEquals(listOf("trade-1"), store.listForOwner(ownerA).map { it.tradeId })
        assertEquals(listOf("trade-2"), store.listForOwner(ownerB).map { it.tradeId })

        assertTrue(store.updateStatus(ownerA, "trade-1", SwapStatus.DONE, updatedAtMs = 3_000L, expectedWipeGeneration = genBefore))
        assertEquals(SwapStatus.DONE, store.listForOwner(ownerA).single().status)

        assertTrue(store.clearOtherOwners(ownerB))
        assertTrue(store.listForOwner(ownerA).isEmpty())
        assertEquals(listOf("trade-2"), store.listForOwner(ownerB).map { it.tradeId })

        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        assertTrue(store.wipeAll())
        assertFalse(store.upsert(trade("trade-3", ownerA, 4_000L), expectedWipeGeneration = genBefore))
        assertFalse(store.updateStatus(ownerB, "trade-2", SwapStatus.DONE, expectedWipeGeneration = genBefore))
        assertTrue(store.listForOwner(ownerA, expectedWipeGeneration = genBefore).isEmpty())
        assertTrue(store.listForOwner(ownerB).isEmpty())
        assertFalse("listForOwner must not recreate DB file after wipe", ctx.getDatabasePath(dbName).exists())
    }

    @Test
    fun enforcesMaxTradesPerAccountEviction() {
        val total = SwapTradeStore.MAX_TRADES_PER_ACCOUNT + 15
        for (i in 1..total) {
            assertTrue(store.upsert(trade("trade-$i", ownerA, 10_000L + i)))
        }
        val stored = store.listForOwner(ownerA)
        assertEquals(SwapTradeStore.MAX_TRADES_PER_ACCOUNT, stored.size)
        assertEquals("trade-$total", stored.first().tradeId)
        assertEquals("trade-16", stored.last().tradeId)
    }
}
