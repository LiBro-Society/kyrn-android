package app.kyrn.feed

import android.util.Log
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

object FeedActions {
    private const val TAG = "FeedActions"

    private val serial = Dispatchers.IO.limitedParallelism(1)
    private val errors = CoroutineExceptionHandler { _, e -> Log.w(TAG, "feed action failed: ${e.javaClass.simpleName}") }
    private val queue = CoroutineScope(SupervisorJob() + serial + errors)
    private val side = CoroutineScope(SupervisorJob() + Dispatchers.IO + errors)
    private val accountGeneration = AtomicLong(0L)

    fun currentGeneration(): Long = accountGeneration.get()

    fun invalidateAccount() {
        accountGeneration.incrementAndGet()
    }

    fun isStillCurrent(expectedGeneration: Long, expectedPubkeyHex: String?): Boolean {
        if (accountGeneration.get() != expectedGeneration) return false
        val state = FeedAccount.state.value
        if (state.wiping) return false
        val expected = expectedPubkeyHex?.trim()?.lowercase()
        val active = state.publicKeyHex?.trim()?.lowercase()
        return !expected.isNullOrEmpty() && active == expected
    }

    fun launch(block: suspend CoroutineScope.() -> Unit): Job = queue.launch(block = block)

    suspend fun <T> run(block: () -> T): T = withContext(NonCancellable + serial) { block() }

    fun background(block: suspend CoroutineScope.() -> Unit): Job = side.launch(block = block)
}
