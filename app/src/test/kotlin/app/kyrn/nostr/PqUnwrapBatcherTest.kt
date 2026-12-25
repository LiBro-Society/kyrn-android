package app.kyrn.nostr

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.bouncycastle.crypto.params.MLKEMPrivateKeyParameters
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

class PqUnwrapBatcherTest {
    private val sk = PqKeys.privateKeyFromSeed64(ByteArray(64) { it.toByte() })

    private class ManualDispatcher : CoroutineDispatcher() {
        val tasks = ArrayDeque<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            synchronized(tasks) { tasks.addLast(block) }
        }

        fun runAll() {
            while (true) {
                val next = synchronized(tasks) { tasks.removeFirstOrNull() } ?: return
                next.run()
            }
        }
    }

    private class CountingScope(private val key: MLKEMPrivateKeyParameters?) :
        ((MLKEMPrivateKeyParameters) -> Unit) -> Boolean {
        val scopes = AtomicInteger()
        val batchSizes = mutableListOf<Int>()
        val ran = AtomicInteger()

        override fun invoke(block: (MLKEMPrivateKeyParameters) -> Unit): Boolean {
            scopes.incrementAndGet()
            if (key == null) return false
            val before = ran.get()
            block(key)
            synchronized(batchSizes) { batchSizes.add(ran.get() - before) }
            return true
        }
    }

    @Test
    fun waitingWrapsShareOneKeyScopePerBatch() = runBlocking {
        val dispatcher = ManualDispatcher()
        val scope = CountingScope(sk)
        val batcher = PqUnwrapBatcher(scope, dispatcher)
        val results = (0 until 100).map { i ->
            async(start = CoroutineStart.UNDISPATCHED) {
                batcher.withKey { key -> assertSame(sk, key); scope.ran.incrementAndGet(); i }
            }
        }
        assertEquals(1, dispatcher.tasks.size)
        dispatcher.runAll()
        assertEquals(listOf(32, 32, 32, 4), scope.batchSizes)
        assertEquals(4, scope.scopes.get())
        assertEquals((0 until 100).toList(), results.awaitAll())
    }

    @Test
    fun noKeyGivesNullToEveryWrap() = runBlocking {
        val dispatcher = ManualDispatcher()
        val scope = CountingScope(null)
        val batcher = PqUnwrapBatcher(scope, dispatcher)
        val results = (0 until 40).map {
            async(start = CoroutineStart.UNDISPATCHED) { batcher.withKey { _ -> "opened" } }
        }
        dispatcher.runAll()
        assertTrue(results.awaitAll().all { it == null })
        assertEquals(2, scope.scopes.get())
    }

    @Test
    fun failingWrapDoesNotBreakOthers() = runBlocking {
        val dispatcher = ManualDispatcher()
        val batcher = PqUnwrapBatcher(CountingScope(sk), dispatcher)
        val results = (0 until 10).map { i ->
            async(start = CoroutineStart.UNDISPATCHED) {
                batcher.withKey { _ -> if (i == 3) throw IllegalStateException("bad wrap") else i }
            }
        }
        dispatcher.runAll()
        assertEquals((0 until 10).map { if (it == 3) null else it }, results.awaitAll())
    }

    @Test
    fun failingKeyScopeFailsTheBatchOnly() = runBlocking {
        val dispatcher = ManualDispatcher()
        val calls = AtomicInteger()
        val batcher = PqUnwrapBatcher({ block ->
            if (calls.incrementAndGet() == 1) throw IllegalStateException("vault")
            block(sk)
            true
        }, dispatcher)
        val first = async(start = CoroutineStart.UNDISPATCHED) { batcher.withKey { _ -> 1 } }
        dispatcher.runAll()
        assertNull(first.await())
        val second = async(start = CoroutineStart.UNDISPATCHED) { batcher.withKey { _ -> 2 } }
        dispatcher.runAll()
        assertEquals(2, second.await())
    }

    @Test
    fun batchCapIsRespected() = runBlocking {
        val dispatcher = ManualDispatcher()
        val scope = CountingScope(sk)
        val batcher = PqUnwrapBatcher(scope, dispatcher, batchMax = 5)
        val results = (0 until 12).map { i ->
            async(start = CoroutineStart.UNDISPATCHED) { batcher.withKey { _ -> scope.ran.incrementAndGet(); i } }
        }
        dispatcher.runAll()
        assertEquals(listOf(5, 5, 2), scope.batchSizes)
        assertEquals((0 until 12).toList(), results.awaitAll())
    }

    @Test
    fun concurrentCallersAllComplete() = runBlocking(Dispatchers.Default) {
        val scope = CountingScope(sk)
        val batcher = PqUnwrapBatcher(scope, Dispatchers.IO)
        withTimeout(20_000) {
            repeat(20) { round ->
                val results = (0 until 200).map { i ->
                    async { batcher.withKey { _ -> scope.ran.incrementAndGet(); round * 1000 + i } }
                }
                assertEquals((0 until 200).map { round * 1000 + it }, results.awaitAll())
            }
        }
        assertEquals(4000, scope.ran.get())
        assertTrue(scope.batchSizes.all { it in 1..PqUnwrapBatcher.BATCH_MAX })
    }

    @Test
    fun queueCapDropsExcessWrapsFailClosed() = runBlocking {
        val dispatcher = ManualDispatcher()
        val scope = CountingScope(sk)
        val batcher = PqUnwrapBatcher(scope, dispatcher, batchMax = 32, maxPending = 3)
        val accepted = (0 until 3).map { i ->
            async(start = CoroutineStart.UNDISPATCHED) { batcher.withKey { _ -> scope.ran.incrementAndGet(); i } }
        }
        val overflow = async(start = CoroutineStart.UNDISPATCHED) {
            batcher.withKey { _ -> scope.ran.incrementAndGet(); 999 }
        }
        assertNull(overflow.await())
        dispatcher.runAll()
        assertEquals(listOf(0, 1, 2), accepted.awaitAll())
        assertEquals(3, scope.ran.get())
    }

    @Test
    fun cancelledCallersSkipCryptoWork() = runBlocking {
        val dispatcher = ManualDispatcher()
        val scope = CountingScope(sk)
        val batcher = PqUnwrapBatcher(scope, dispatcher)
        val a = async(start = CoroutineStart.UNDISPATCHED) { batcher.withKey { _ -> scope.ran.incrementAndGet(); "a" } }
        val b = async(start = CoroutineStart.UNDISPATCHED) { batcher.withKey { _ -> scope.ran.incrementAndGet(); "b" } }
        val c = async(start = CoroutineStart.UNDISPATCHED) { batcher.withKey { _ -> scope.ran.incrementAndGet(); "c" } }
        a.cancel()
        b.cancel()
        dispatcher.runAll()
        assertEquals("c", c.await())
        assertEquals(1, scope.ran.get())

        val beforeScopes = scope.scopes.get()
        val d = async(start = CoroutineStart.UNDISPATCHED) { batcher.withKey { _ -> scope.ran.incrementAndGet(); "d" } }
        d.cancel()
        dispatcher.runAll()
        assertEquals(beforeScopes, scope.scopes.get())
    }

    @Test
    fun failedPostCheckInKeyScopeRetractsBatchResults() = runBlocking {
        val dispatcher = ManualDispatcher()
        val batcher = PqUnwrapBatcher({ block ->
            block(sk)
            false
        }, dispatcher)
        val results = (0 until 4).map { i ->
            async(start = CoroutineStart.UNDISPATCHED) { batcher.withKey { _ -> "secret-$i" } }
        }
        dispatcher.runAll()
        assertTrue(results.awaitAll().all { it == null })
    }
}
