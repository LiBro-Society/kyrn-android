package app.kyrn.nostr

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import org.bouncycastle.crypto.params.MLKEMPrivateKeyParameters

class PqUnwrapBatcher(
    private val keyScope: ((MLKEMPrivateKeyParameters) -> Unit) -> Boolean,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val batchMax: Int = BATCH_MAX,
    private val maxPending: Int = MAX_PENDING
) {
    private class Job<T : Any>(
        val block: (MLKEMPrivateKeyParameters) -> T?,
        private val callerJob: kotlinx.coroutines.Job?
    ) {
        val result = CompletableDeferred<T?>()

        fun isActive(): Boolean = result.isActive && (callerJob == null || callerJob.isActive)

        fun compute(sk: MLKEMPrivateKeyParameters): Any? {
            if (!isActive()) return null
            return try {
                block(sk)
            } catch (_: Exception) {
                null
            }
        }

        @Suppress("UNCHECKED_CAST")
        fun completeWith(value: Any?) {
            result.complete(value as T?)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val lock = Any()
    private val pending = ArrayDeque<Job<*>>()
    private var draining = false
    private var lastDropLogMs = 0L

    init {
        require(batchMax >= 1) { "batchMax must be at least 1" }
        require(maxPending >= 1) { "maxPending must be at least 1" }
    }

    suspend fun <T : Any> withKey(block: (MLKEMPrivateKeyParameters) -> T?): T? {
        val callerJob = currentCoroutineContext()[kotlinx.coroutines.Job]
        if (callerJob != null && !callerJob.isActive) return null
        val job = Job(block, callerJob)
        val start = synchronized(lock) {
            if (pending.size >= maxPending) {
                val now = System.currentTimeMillis()
                if (now - lastDropLogMs >= DROP_LOG_INTERVAL_MS) {
                    lastDropLogMs = now
                    try { Log.w(TAG, "Dropped pq1 unwrap: batcher queue full") } catch (_: Exception) { }
                }
                return null
            }
            pending.addLast(job)
            if (draining) false else {
                draining = true
                true
            }
        }
        if (start) scope.launch { drain() }
        return try {
            job.result.await()
        } catch (e: CancellationException) {
            job.result.cancel()
            throw e
        }
    }

    private fun drain() {
        var stopped = false
        try {
            while (true) {
                val batch = synchronized(lock) {
                    if (pending.isEmpty()) {
                        draining = false
                        stopped = true
                        return
                    }
                    List(minOf(batchMax, pending.size)) { pending.removeFirst() }
                }
                runBatch(batch)
            }
        } finally {
            if (!stopped) {
                val restart = synchronized(lock) {
                    if (pending.isNotEmpty()) {
                        true
                    } else {
                        draining = false
                        false
                    }
                }
                if (restart) scope.launch { drain() }
            }
        }
    }

    private fun runBatch(batch: List<Job<*>>) {
        try {
            val active = batch.filter { it.isActive() }
            if (active.isEmpty()) return
            val results = ArrayList<Pair<Job<*>, Any?>>(active.size)
            val ok = try {
                keyScope { sk ->
                    active.forEach { job ->
                        results.add(job to job.compute(sk))
                    }
                }
            } catch (_: Exception) {
                false
            }
            if (ok) {
                results.forEach { (job, value) -> job.completeWith(value) }
            }
        } finally {
            batch.forEach { it.result.complete(null) }
        }
    }

    companion object {
        private const val TAG = "PqUnwrapBatcher"
        private const val DROP_LOG_INTERVAL_MS = 30_000L

        const val BATCH_MAX = 32

        const val MAX_PENDING = 256

        @Volatile
        private var shared: PqUnwrapBatcher? = null

        fun forAccount(context: Context): PqUnwrapBatcher = shared ?: synchronized(this) {
            shared ?: run {
                val app = context.applicationContext
                PqUnwrapBatcher({ block -> PqAccountKey.useOwnPrivateKey(app) { sk -> block(sk) } != null })
                    .also { shared = it }
            }
        }
    }
}
