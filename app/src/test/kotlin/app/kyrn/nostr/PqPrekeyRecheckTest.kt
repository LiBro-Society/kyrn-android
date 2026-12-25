package app.kyrn.nostr

import android.app.Application
import android.os.Build
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
@OptIn(ExperimentalCoroutinesApi::class)
class PqPrekeyRecheckTest {
    private lateinit var app: Application
    private lateinit var scope: CoroutineScope
    private var now = 1_000_000_000L
    private var own: String? = hex(1)
    private var connected = true
    private var appUsers = mutableSetOf<String>()
    private val fetched = mutableListOf<String>()
    private var answer: (String) -> PqPrekeyLookup = { PqPrekeyLookup.None }
    private var gate: CompletableDeferred<Unit>? = null

    private val savedNow = PqPrekeyRecheck.nowMs
    private val savedAccount = PqPrekeyRecheck.accountSource
    private val savedConnected = PqPrekeyRecheck.relayConnected
    private val savedFetcher = PqPrekeyRecheck.fetcher
    private val savedAppUser = PqPrekeyRecheck.isAppUser
    private val savedScope = PqPrekeyRecheck.scope
    private val savedPinsAccount = PqPins.accountSource

    private fun hex(i: Int): String = "%064x".format(i)

    private fun key(i: Int): ByteArray =
        PqKeys.privateKeyFromSeed64(ByteArray(64) { (it * 5 + i).toByte() }).publicKey

    private fun accepted(i: Int, createdAt: Long = 100L + i) =
        PqPrekey.Result.Accepted(key(i), createdAt, i.toString().padStart(64, '0'))

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
        PqPrekeyRecheck.resetForTests()
        PqPrekeyRecheck.nowMs = { now }
        PqPrekeyRecheck.accountSource = { own }
        PqPrekeyRecheck.relayConnected = { connected }
        PqPrekeyRecheck.isAppUser = { _, _, contact -> contact in appUsers }
        PqPrekeyRecheck.fetcher = { _, contact ->
            fetched.add(contact)
            gate?.await()
            answer(contact)
        }
        PqPrekeyRecheck.scope = scope
        PqPins.accountSource = { own }
        PqPins.wipe(app)
    }

    @After
    fun tearDown() {
        PqPrekeyRecheck.resetForTests()
        PqPrekeyRecheck.nowMs = savedNow
        PqPrekeyRecheck.accountSource = savedAccount
        PqPrekeyRecheck.relayConnected = savedConnected
        PqPrekeyRecheck.fetcher = savedFetcher
        PqPrekeyRecheck.isAppUser = savedAppUser
        PqPrekeyRecheck.scope = savedScope
        PqPins.wipe(app)
        PqPins.accountSource = savedPinsAccount
        scope.cancel()
    }

    @Test
    fun noRecheckWithinAnHourThenRecheckAfter() {
        val c = hex(2)
        appUsers += c
        PqPrekeyRecheck.onChatOpen(app, c)
        assertEquals(listOf(c), fetched)
        now += PqPrekeyRecheck.INTERVAL_MS - 1
        PqPrekeyRecheck.onChatOpen(app, c)
        PqPrekeyRecheck.onAppMessage(app, c, allowedConversation = true)
        assertEquals(1, fetched.size)
        now += 1
        PqPrekeyRecheck.onChatOpen(app, c)
        assertEquals(2, fetched.size)
    }

    @Test
    fun onlyAppUsersOwnAccountValidKeysAndConnectedRelays() {
        val stranger = hex(3)
        PqPrekeyRecheck.onChatOpen(app, stranger)
        PqPrekeyRecheck.onChatOpen(app, own!!)
        PqPrekeyRecheck.onChatOpen(app, "not-hex")
        PqPrekeyRecheck.onChatOpen(app, hex(4).uppercase().take(63))
        assertTrue(fetched.isEmpty())
        appUsers += stranger
        connected = false
        PqPrekeyRecheck.onChatOpen(app, stranger)
        assertTrue(fetched.isEmpty())
        connected = true
        own = null
        PqPrekeyRecheck.onChatOpen(app, stranger)
        assertTrue(fetched.isEmpty())
        own = hex(1)
        PqPrekeyRecheck.onChatOpen(app, stranger.uppercase())
        assertEquals(listOf(stranger), fetched)
    }

    @Test
    fun incomingMessageFromARequestWaitsUntilOpened() {
        val requester = hex(5)
        appUsers += requester
        PqPrekeyRecheck.onAppMessage(app, requester, allowedConversation = false)
        assertTrue(fetched.isEmpty())
        PqPrekeyRecheck.onAppMessage(app, requester, allowedConversation = true)
        assertEquals(1, fetched.size)

        val pinned = hex(6)
        PqPins.apply(app, own!!, pinned, accepted(6))
        PqPrekeyRecheck.onAppMessage(app, pinned, allowedConversation = false)
        assertEquals(listOf(requester, pinned), fetched)
    }

    @Test
    fun validResultGoesThroughPinRulesAndFailedOrEmptyKeepsThePin() {
        val c = hex(7)
        appUsers += c
        PqPins.apply(app, own!!, c, accepted(7))
        val before = (PqPins.lookup(app, own!!, c) as PqPins.PinLookup.Pinned).pin

        for (result in listOf(PqPrekeyLookup.Failed, PqPrekeyLookup.None)) {
            answer = { result }
            PqPrekeyRecheck.clear()
            PqPrekeyRecheck.onChatOpen(app, c)
            val after = (PqPins.lookup(app, own!!, c) as PqPins.PinLookup.Pinned).pin
            assertTrue(after.publicKey.contentEquals(before.publicKey))
            assertTrue(PqPins.keyChanges(app, own!!, c).isEmpty())
        }

        answer = { PqPrekeyLookup.Found(accepted(8, createdAt = 500L)) }
        PqPrekeyRecheck.clear()
        PqPrekeyRecheck.onChatOpen(app, c)
        val changed = (PqPins.lookup(app, own!!, c) as PqPins.PinLookup.Pinned).pin
        assertTrue(changed.publicKey.contentEquals(key(8)))
        assertEquals(1, PqPins.keyChanges(app, own!!, c).size)
        assertEquals(3, fetched.size)
    }

    @Test
    fun noAnswerLetsALaterOpenTryAgainButAnEmptyAnswerCounts() {
        val c = hex(9)
        appUsers += c
        answer = { PqPrekeyLookup.Failed }
        PqPrekeyRecheck.onChatOpen(app, c)
        PqPrekeyRecheck.onChatOpen(app, c)
        assertEquals(2, fetched.size)
        answer = { PqPrekeyLookup.None }
        PqPrekeyRecheck.onChatOpen(app, c)
        PqPrekeyRecheck.onChatOpen(app, c)
        assertEquals(3, fetched.size)
    }

    @Test
    fun sendingNeverWaitsForARecheck() {
        val c = hex(10)
        appUsers += c
        PqPins.apply(app, own!!, c, accepted(10))
        gate = CompletableDeferred()
        PqPrekeyRecheck.onChatOpen(app, c)
        assertEquals(1, fetched.size)
        val wrapKey = DmWrapKeys.forSender(app, own!!).keyFor(c)
        assertTrue(wrapKey is WrapKey.Pq)
        gate!!.complete(Unit)
    }

    @Test
    fun wipeAndAccountSwitchForgetTheTimes() {
        val c = hex(11)
        appUsers += c
        PqPrekeyRecheck.onChatOpen(app, c)
        PqPrekeyRecheck.clear()
        PqPrekeyRecheck.onChatOpen(app, c)
        assertEquals(2, fetched.size)

        own = hex(12)
        PqPrekeyRecheck.onChatOpen(app, c)
        assertEquals(3, fetched.size)
        own = hex(1)
        PqPrekeyRecheck.onChatOpen(app, c)
        assertEquals(4, fetched.size)
    }

    @Test
    fun aFetchOnSendCountsAsACheck() {
        val c = hex(13)
        appUsers += c
        PqPrekeyRecheck.noteChecked(own!!, c)
        PqPrekeyRecheck.onChatOpen(app, c)
        assertTrue(fetched.isEmpty())
        now += PqPrekeyRecheck.INTERVAL_MS
        PqPrekeyRecheck.onChatOpen(app, c)
        assertEquals(1, fetched.size)
    }

    @Test
    fun atMostFourInFlight() {
        gate = CompletableDeferred()
        val contacts = (100 until 110).map(::hex)
        appUsers += contacts
        contacts.forEach { PqPrekeyRecheck.onChatOpen(app, it) }
        assertEquals(PqPrekeyRecheck.MAX_IN_FLIGHT, fetched.size)
        PqPrekeyRecheck.onChatOpen(app, contacts[0])
        assertEquals(PqPrekeyRecheck.MAX_IN_FLIGHT, fetched.size)
        gate!!.complete(Unit)
        gate = null
        contacts.forEach { PqPrekeyRecheck.onChatOpen(app, it) }
        assertEquals(contacts.size, fetched.size)
    }

    @Test
    fun atMostThirtyPerTenMinutes() {
        val contacts = (200 until 250).map(::hex)
        appUsers += contacts
        contacts.forEach { PqPrekeyRecheck.onChatOpen(app, it) }
        assertEquals(PqPrekeyRecheck.MAX_PER_WINDOW, fetched.size)
        now += PqPrekeyRecheck.WINDOW_MS - 1
        contacts.forEach { PqPrekeyRecheck.onChatOpen(app, it) }
        assertEquals(PqPrekeyRecheck.MAX_PER_WINDOW, fetched.size)
        now += 1
        contacts.forEach { PqPrekeyRecheck.onChatOpen(app, it) }
        assertEquals(contacts.size, fetched.size)
    }

    @Test
    fun lastCheckTimesAreBounded() {
        repeat(PqPrekeyRecheck.MAX_TRACKED + 100) { PqPrekeyRecheck.noteChecked(own!!, hex(1000 + it)) }
        assertEquals(PqPrekeyRecheck.MAX_TRACKED, PqPrekeyRecheck.trackedForTests())
        appUsers += hex(1000)
        PqPrekeyRecheck.onChatOpen(app, hex(1000))
        assertEquals(1, fetched.size)
    }
}
