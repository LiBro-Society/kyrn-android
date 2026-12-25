package app.kyrn.nostr

import android.content.Context
import android.util.Log
import app.kyrn.feed.FeedAccount
import app.kyrn.feed.FeedNetwork
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

object PqPrekeyRecheck {
    private const val TAG = "PqPrekeyRecheck"

    const val INTERVAL_MS = 60L * 60L * 1000L
    const val MAX_TRACKED = 512
    const val MAX_IN_FLIGHT = 4
    const val WINDOW_MS = 10L * 60L * 1000L
    const val MAX_PER_WINDOW = 30

    private val HEX64 = Regex("^[0-9a-f]{64}$")
    private val lock = Any()

    @Volatile
    internal var nowMs: () -> Long = { System.currentTimeMillis() }

    @Volatile
    internal var accountSource: () -> String? = { FeedAccount.state.value.publicKeyHex }

    @Volatile
    internal var relayConnected: (Context) -> Boolean = { RelayPool.getInstance(it).isConnected.value }

    @Volatile
    internal var fetcher: suspend (Context, String) -> PqPrekeyLookup =
        { context, key -> FeedNetwork.fetchPqPrekey(context, key) }

    @Volatile
    internal var isAppUser: (Context, String, String) -> Boolean = { context, own, contact ->
        PqPins.hasPin(context, own, contact) || DmRecipients.isAppContact(context, contact)
    }

    @Volatile
    internal var scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var account: String? = null
    private val lastCheck = object : LinkedHashMap<String, Long>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean = size > MAX_TRACKED
    }
    private val running = HashSet<String>()
    private var inFlight = 0
    private var generation = 0L
    private val starts = ArrayDeque<Long>()

    private fun norm(pubkey: String?): String? = pubkey?.trim()?.lowercase()?.takeIf { HEX64.matches(it) }

    fun onChatOpen(context: Context, contactPubkey: String) {
        val own = norm(accountSource()) ?: return
        val contact = norm(contactPubkey) ?: return
        if (contact == own) return
        if (!safeIsAppUser(context, own, contact)) return
        maybeStart(context, own, contact)
    }

    fun onAppMessage(context: Context, senderPubkey: String, allowedConversation: Boolean) {
        val own = norm(accountSource()) ?: return
        val contact = norm(senderPubkey) ?: return
        if (contact == own) return
        val pinned = try { PqPins.hasPin(context, own, contact) } catch (_: Exception) { false }
        if (!pinned && !allowedConversation) return
        maybeStart(context, own, contact)
    }

    fun noteChecked(ownPubkey: String, contactPubkey: String) {
        val own = norm(ownPubkey) ?: return
        val contact = norm(contactPubkey) ?: return
        synchronized(lock) {
            switchTo(own)
            lastCheck[contact] = nowMs()
        }
    }

    fun clear() {
        synchronized(lock) {
            account = null
            lastCheck.clear()
            running.clear()
            generation++
        }
    }

    private fun safeIsAppUser(context: Context, own: String, contact: String): Boolean =
        try { isAppUser(context, own, contact) } catch (_: Exception) { false }

    private fun switchTo(own: String) {
        if (account != own) {
            account = own
            lastCheck.clear()
            running.clear()
            generation++
        }
    }

    internal class Ticket(val generation: Long, val previous: Long?)

    internal fun tryStart(own: String, contact: String, now: Long): Ticket? = synchronized(lock) {
        switchTo(own)
        if (contact in running) return null
        val last = lastCheck[contact]
        if (last != null && now - last in 0 until INTERVAL_MS) return null
        if (inFlight >= MAX_IN_FLIGHT) return null
        while (starts.isNotEmpty() && now - starts.first() !in 0 until WINDOW_MS) starts.removeFirst()
        if (starts.size >= MAX_PER_WINDOW) return null
        starts.addLast(now)
        inFlight++
        running.add(contact)
        lastCheck[contact] = now
        Ticket(generation, last)
    }

    internal fun finish(contact: String, t: Ticket, noAnswer: Boolean) {
        synchronized(lock) {
            inFlight = (inFlight - 1).coerceAtLeast(0)
            if (t.generation != generation) return
            running.remove(contact)
            if (noAnswer) {
                if (t.previous != null) lastCheck[contact] = t.previous else lastCheck.remove(contact)
            }
        }
    }

    private fun maybeStart(context: Context, own: String, contact: String) {
        val app = context.applicationContext
        val connected = try { relayConnected(app) } catch (_: Exception) { false }
        if (!connected) return
        val ticket = tryStart(own, contact, nowMs()) ?: return
        scope.launch {
            var noAnswer = true
            try {
                when (val found = fetcher(app, contact)) {
                    is PqPrekeyLookup.Found -> {
                        noAnswer = false
                        PqPins.apply(app, own, contact, found.prekey)
                    }
                    PqPrekeyLookup.None -> noAnswer = false
                    PqPrekeyLookup.Failed -> Unit
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                Log.w(TAG, "Prekey re-check failed")
            } finally {
                finish(contact, ticket, noAnswer)
            }
        }
    }

    internal fun trackedForTests(): Int = synchronized(lock) { lastCheck.size }

    internal fun resetForTests() {
        synchronized(lock) {
            account = null
            lastCheck.clear()
            running.clear()
            inFlight = 0
            starts.clear()
            generation++
        }
    }
}
