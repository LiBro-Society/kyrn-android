package app.kyrn.nostr

import android.os.Build
import android.os.Looper
import app.kyrn.services.ChatStateHub
import app.kyrn.services.ContactStore
import app.kyrn.services.ChatStore
import app.kyrn.services.InMemoryChatStoreCipher
import app.kyrn.services.RequestGate
import app.kyrn.services.SeenMessageLedger
import java.io.File
import java.util.Base64
import app.kyrn.shell.DmMessage
import app.kyrn.shell.DmRoute
import app.kyrn.shell.InboxLogic
import app.kyrn.shell.MergedConversation
import app.kyrn.services.BlockedPeerStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
@OptIn(ExperimentalCoroutinesApi::class)
class Nip17StrangerInboxTest {
    private lateinit var scope: CoroutineScope
    private lateinit var conversationRepository: ChatStore
    private lateinit var conversationDatabaseName: String

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        ChatStateHub.clear()
        conversationDatabaseName = "nip17-stranger-${UUID.randomUUID()}.db"
        conversationRepository = ChatStore(
            context = RuntimeEnvironment.getApplication(),
            dispatcher = Dispatchers.Unconfined,
            databaseName = conversationDatabaseName,
            cipher = InMemoryChatStoreCipher()
        )
        ChatStateHub.setChatStoreForTest(conversationRepository)
    }

    @After
    fun tearDown() {
        ChatStateHub.clear()
        ChatStateHub.setChatStoreForTest(null)
        conversationRepository.closeForTest()
        RuntimeEnvironment.getApplication()
            .deleteDatabase(conversationDatabaseName)
        scope.cancel()
        Dispatchers.resetMain()
    }

    @Test
    fun stranger_plain_text_is_stored() {
        val h = harness()
        val sender = NostrIdentity.generate()
        val recipient = NostrIdentity.generate()
        val rumor = Nip17TestWraps.rumor(
            senderPublicKeyHex = sender.publicKeyHex,
            recipientPublicKeyHex = recipient.publicKeyHex,
            content = "hi from another app"
        )

        h.handler.onGiftWrap(Nip17TestWraps.wrapRumor(rumor, sender, recipient.publicKeyHex), recipient)
        waitUntil { ChatStateHub.privateMessages.value.values.flatten().any { it.content == "hi from another app" } }

        val chats = ChatStateHub.privateMessages.value
        val expectedKey = ContactStore.canonicalConversationId(
            "nostr_" + sender.publicKeyHex.lowercase().take(16)
        )
        assertEquals(setOf(expectedKey), chats.keys)
        val stored = chats.getValue(expectedKey)
        assertEquals(1, stored.size)
        assertEquals("hi from another app", stored.single().content)
        assertEquals(sender.publicKeyHex.lowercase(), stored.single().senderNostrPubkey?.lowercase())
        verify(h.seenStore, never()).markDelivered(any())
        verify(h.seenStore, never()).markReadReceiptSent(any())
    }

    @Test
    fun stranger_kind15_is_one_line() {
        val h = harness()
        val sender = NostrIdentity.generate()
        val recipient = NostrIdentity.generate()
        val rumor = Nip17TestWraps.rumor(
            senderPublicKeyHex = sender.publicKeyHex,
            recipientPublicKeyHex = recipient.publicKeyHex,
            content = "https://files.example/x.jpg",
            kind = NostrKind.FILE_MESSAGE,
            tags = listOf(
                listOf("p", recipient.publicKeyHex),
                listOf("file-type", "image/jpeg")
            )
        )
        h.handler.onGiftWrap(Nip17TestWraps.wrapRumor(rumor, sender, recipient.publicKeyHex), recipient)
        settle()

        val stored = ChatStateHub.privateMessages.value.values.flatten()
        assertTrue(stored.size <= 1)
        assertTrue(stored.none { it.content.contains("files.example") })
        verify(h.seenStore, never()).markDelivered(any())
        verify(h.seenStore, never()).markReadReceiptSent(any())
    }

    @Test
    fun stranger_text_is_a_request() {
        val sender = NostrIdentity.generate()
        val senderHex = sender.publicKeyHex.lowercase()
        val conv = MergedConversation(
            id = "acct:$senderHex",
            accountPubkey = senderHex,
            nickname = null,
            aliases = emptySet(),
            messages = listOf(
                DmMessage(id = "m1", timeMs = 1L, fromMe = false, text = "hi", route = DmRoute.NOSTR)
            )
        )

        assertTrue(InboxLogic.isRequest(conv, follows = emptySet(), accepted = emptySet()))
        assertFalse(InboxLogic.isRequest(conv, follows = setOf(senderHex), accepted = emptySet()))
    }

    @Test
    fun blocked_stranger_text_dropped() {
        val h = harness()
        val sender = NostrIdentity.generate()
        val recipient = NostrIdentity.generate()
        val senderHex = sender.publicKeyHex.lowercase()
        BlockedPeerStore.blockAccount(RuntimeEnvironment.getApplication(), senderHex)
        try {
            val rumor = Nip17TestWraps.rumor(
                senderPublicKeyHex = sender.publicKeyHex,
                recipientPublicKeyHex = recipient.publicKeyHex,
                content = "blocked hello"
            )

            h.handler.onGiftWrap(Nip17TestWraps.wrapRumor(rumor, sender, recipient.publicKeyHex), recipient)

            assertTrue(ChatStateHub.privateMessages.value.values.flatten().isEmpty())
            verify(h.seenStore, never()).markDelivered(any())
            verify(h.seenStore, never()).markReadReceiptSent(any())
        } finally {
            BlockedPeerStore.unblockAccount(RuntimeEnvironment.getApplication(), senderHex)
        }
    }

    @Test
    fun same_text_twice_stored_once() {
        val h = harness()
        val sender = NostrIdentity.generate()
        val recipient = NostrIdentity.generate()
        val rumor = Nip17TestWraps.rumor(
            senderPublicKeyHex = sender.publicKeyHex,
            recipientPublicKeyHex = recipient.publicKeyHex,
            content = "hi again"
        )
        val firstWrap = Nip17TestWraps.wrapRumor(rumor, sender, recipient.publicKeyHex)
        val secondWrap = Nip17TestWraps.wrapRumor(rumor, sender, recipient.publicKeyHex)

        h.handler.onGiftWrap(firstWrap, recipient)
        waitUntil { ChatStateHub.privateMessages.value.values.flatten().any { it.content == "hi again" } }
        h.handler.onGiftWrap(firstWrap, recipient)
        h.handler.onGiftWrap(secondWrap, recipient)
        settle()

        val stored = ChatStateHub.privateMessages.value.values.flatten()
        assertEquals(1, stored.size)
        assertEquals("hi again", stored.single().content)
    }

    @Test
    fun forged_outer_wrap_rejected_without_poisoning_dedupe() {
        val h = harness()
        val sender = NostrIdentity.generate()
        val recipient = NostrIdentity.generate()
        val rumor = Nip17TestWraps.rumor(
            senderPublicKeyHex = sender.publicKeyHex,
            recipientPublicKeyHex = recipient.publicKeyHex,
            content = "authentic after forgery"
        )
        val realWrap = Nip17TestWraps.wrapRumor(rumor, sender, recipient.publicKeyHex)
        val badSig = realWrap.sig!!.dropLast(1) + if (realWrap.sig!!.endsWith('0')) '1' else '0'
        val forgedSameId = realWrap.copy(sig = badSig)

        h.handler.onGiftWrap(forgedSameId, recipient)
        val wrongKind = realWrap.copy(kind = NostrKind.DIRECT_MESSAGE)
        h.handler.onGiftWrap(wrongKind, recipient)
        val farFuture = NostrEvent(
            pubkey = sender.publicKeyHex,
            createdAt = (System.currentTimeMillis() / 1000L + 3600L).toInt(),
            kind = NostrKind.GIFT_WRAP,
            tags = listOf(listOf("p", recipient.publicKeyHex)),
            content = realWrap.content
        ).sign(sender.privateKeyHex)
        h.handler.onGiftWrap(farFuture, recipient)
        settle()
        assertTrue(ChatStateHub.privateMessages.value.values.flatten().isEmpty())

        h.handler.onGiftWrap(realWrap, recipient)
        waitUntil { ChatStateHub.privateMessages.value.values.flatten().any { it.content == "authentic after forgery" } }
        assertEquals(1, ChatStateHub.privateMessages.value.values.flatten().size)
    }

    @Test
    fun self_copy_large_group_group_kind15_and_unaddressed_are_dropped() {
        val h = harness()
        val me = NostrIdentity.generate()
        val bob = NostrIdentity.generate()
        val carol = NostrIdentity.generate()

        val selfCopy = Nip17TestWraps.rumor(
            senderPublicKeyHex = me.publicKeyHex,
            recipientPublicKeyHex = bob.publicKeyHex,
            content = "my own sent copy"
        )
        h.handler.onGiftWrap(Nip17TestWraps.wrapRumor(selfCopy, me, me.publicKeyHex), me)

        val manyOthers = (0 until 15).map { NostrIdentity.generate().publicKeyHex }
        val bigGroup = Nip17TestWraps.rumor(
            senderPublicKeyHex = bob.publicKeyHex,
            recipientPublicKeyHex = me.publicKeyHex,
            content = "big group text",
            tags = (listOf(me.publicKeyHex) + manyOthers).map { listOf("p", it) }
        )
        h.handler.onGiftWrap(Nip17TestWraps.wrapRumor(bigGroup, bob, me.publicKeyHex), me)

        val groupAttachment = Nip17TestWraps.rumor(
            senderPublicKeyHex = bob.publicKeyHex,
            recipientPublicKeyHex = me.publicKeyHex,
            content = "https://files.example/group.jpg",
            kind = NostrKind.FILE_MESSAGE,
            tags = listOf(listOf("p", me.publicKeyHex), listOf("p", carol.publicKeyHex))
        )
        h.handler.onGiftWrap(Nip17TestWraps.wrapRumor(groupAttachment, bob, me.publicKeyHex), me)

        val unaddressed = Nip17TestWraps.rumor(
            senderPublicKeyHex = bob.publicKeyHex,
            recipientPublicKeyHex = carol.publicKeyHex,
            content = "not addressed to me",
            tags = listOf(listOf("p", carol.publicKeyHex))
        )
        h.handler.onGiftWrap(Nip17TestWraps.wrapRumor(unaddressed, bob, me.publicKeyHex), me)

        settle()
        assertTrue(ChatStateHub.privateMessages.value.values.flatten().isEmpty())
    }

    @Test
    fun oversized_content_or_excess_tags_or_saturated_in_flight_dropped_synchronously() {
        val pausedDispatcher = kotlinx.coroutines.test.StandardTestDispatcher()
        val pausedScope = CoroutineScope(SupervisorJob() + pausedDispatcher)
        try {
            val application = RuntimeEnvironment.getApplication()
            ChatStateHub.setNickname("recipient")
            val handler = OnlineDmHandler(
                application = application,
                scope = pausedScope,
                seenStoreProvider = { mock<SeenMessageLedger>() }
            )
            val recipient = NostrIdentity.generate()
            val nowSec = (System.currentTimeMillis() / 1000L).toInt()
            val inFlightField = OnlineDmHandler::class.java.getDeclaredField("inFlightGiftWraps").apply {
                isAccessible = true
            }
            val inFlight = inFlightField.get(handler) as java.util.concurrent.atomic.AtomicInteger

            val oversized = NostrEvent(
                id = "1".repeat(64),
                pubkey = "2".repeat(64),
                createdAt = nowSec,
                kind = NostrKind.GIFT_WRAP,
                tags = listOf(listOf("p", recipient.publicKeyHex)),
                content = "x".repeat(200_001),
                sig = "3".repeat(128)
            )
            handler.onGiftWrap(oversized, recipient)
            assertEquals(0, inFlight.get())

            val manyTags = NostrEvent(
                id = "4".repeat(64),
                pubkey = "5".repeat(64),
                createdAt = nowSec,
                kind = NostrKind.GIFT_WRAP,
                tags = List(65) { listOf("p", recipient.publicKeyHex) },
                content = "short",
                sig = "6".repeat(128)
            )
            handler.onGiftWrap(manyTags, recipient)
            assertEquals(0, inFlight.get())

            repeat(200) { i ->
                val hexId = i.toString(16).padStart(64, '0')
                val frame = NostrEvent(
                    id = hexId,
                    pubkey = "7".repeat(64),
                    createdAt = nowSec,
                    kind = NostrKind.GIFT_WRAP,
                    tags = listOf(listOf("p", recipient.publicKeyHex)),
                    content = "bad",
                    sig = "0".repeat(128)
                )
                handler.onGiftWrap(frame, recipient, relayUrl = "wss://hostile.example")
            }
            assertEquals(OnlineDmHandler.MAX_IN_FLIGHT_PER_RELAY, inFlight.get())

            repeat(600) { i ->
                val hexId = (1000 + i).toString(16).padStart(64, '0')
                val frame = NostrEvent(
                    id = hexId,
                    pubkey = "7".repeat(64),
                    createdAt = nowSec,
                    kind = NostrKind.GIFT_WRAP,
                    tags = listOf(listOf("p", recipient.publicKeyHex)),
                    content = "bad",
                    sig = "0".repeat(128)
                )
                handler.onGiftWrap(frame, recipient, relayUrl = "wss://relay-${i % 5}.example")
            }
            assertEquals(OnlineDmHandler.MAX_IN_FLIGHT_GIFT_WRAPS, inFlight.get())
            pausedDispatcher.scheduler.advanceUntilIdle()
            assertEquals(0, inFlight.get())
        } finally {
            pausedScope.cancel()
        }
    }

    @Test
    fun text_dm_notifies_accepted_silent_for_stranger() {
        val h = harness(inBackground = true)
        val stranger = NostrIdentity.generate()
        val accepted = NostrIdentity.generate()
        val recipient = NostrIdentity.generate()
        val acceptedHex = accepted.publicKeyHex.lowercase()

        RequestGate.setLiveAllowPredicate { ids -> ids.any { it.equals(acceptedHex, ignoreCase = true) } }
        try {
            val strangerRumor = Nip17TestWraps.rumor(
                senderPublicKeyHex = stranger.publicKeyHex,
                recipientPublicKeyHex = recipient.publicKeyHex,
                content = "open this link https://evil.example"
            )
            h.handler.onGiftWrap(Nip17TestWraps.wrapRumor(strangerRumor, stranger, recipient.publicKeyHex), recipient)
            waitUntil { ChatStateHub.privateMessages.value.values.flatten().any { it.content.contains("evil.example") } }
            assertTrue("stranger DM must not notify", h.notified.isEmpty())

            val acceptedRumor = Nip17TestWraps.rumor(
                senderPublicKeyHex = accepted.publicKeyHex,
                recipientPublicKeyHex = recipient.publicKeyHex,
                content = "hello from amethyst"
            )
            h.handler.onGiftWrap(Nip17TestWraps.wrapRumor(acceptedRumor, accepted, recipient.publicKeyHex), recipient)
            waitUntil { ChatStateHub.privateMessages.value.values.flatten().any { it.content == "hello from amethyst" } }
            assertEquals(1, h.notified.size)
            assertEquals("hello from amethyst", h.notified.single().preview)
            assertTrue(h.notified.single().inBackground)
        } finally {
            RequestGate.clear()
        }
    }

    @Test
    fun app_dm_notifies_accepted_and_tracks_active_peer() {
        val h = harness(inBackground = false)
        val accepted = NostrIdentity.generate()
        val recipient = NostrIdentity.generate()
        val acceptedHex = accepted.publicKeyHex.lowercase()
        val convId = ContactStore.canonicalConversationId("nostr_${acceptedHex.take(16)}")
        ChatStateHub.setSelectedPrivateChatPeer(convId)

        RequestGate.setLiveAllowPredicate { ids -> ids.any { it.equals(acceptedHex, ignoreCase = true) } }
        try {
            val rumor = Nip17TestWraps.rumor(
                senderPublicKeyHex = accepted.publicKeyHex,
                recipientPublicKeyHex = recipient.publicKeyHex,
                content = "hi kyrn"
            )
            h.handler.onGiftWrap(Nip17TestWraps.wrapRumor(rumor, accepted, recipient.publicKeyHex), recipient)
            waitUntil { ChatStateHub.privateMessages.value.values.flatten().any { it.content == "hi kyrn" } }
            assertEquals(1, h.notified.size)
            assertEquals(convId, h.notified.single().conversationID)
            assertEquals("hi kyrn", h.notified.single().preview)
            assertFalse(h.notified.single().inBackground)
            assertEquals(convId, h.notified.single().activePeer)
        } finally {
            RequestGate.clear()
        }
    }

    private data class NotifCall(
        val conversationID: String,
        val senderNickname: String,
        val preview: String,
        val inBackground: Boolean,
        val activePeer: String?
    )

    private class Harness(
        val seenStore: SeenMessageLedger,
        val handler: OnlineDmHandler,
        val notified: MutableList<NotifCall>
    )

    private fun harness(inBackground: Boolean = false): Harness {
        val application = RuntimeEnvironment.getApplication()
        ChatStateHub.setNickname("recipient")
        val seenStore = mock<SeenMessageLedger>()
        val notified = mutableListOf<NotifCall>()
        val handler = OnlineDmHandler(
            application = application,
            scope = scope,
            seenStoreProvider = { seenStore },
            isAppInBackgroundProvider = { inBackground },
            onPrivateMessageNotification = { convId, nick, preview, bg, active ->
                notified.add(NotifCall(convId, nick, preview, bg, active))
            }
        )
        return Harness(seenStore, handler, notified)
    }

    private fun waitUntil(predicate: () -> Boolean) {
        runBlocking {
            withTimeout(5_000) {
                while (true) {
                    Shadows.shadowOf(Looper.getMainLooper()).idle()
                    if (predicate()) break
                    delay(10)
                }
            }
        }
    }

    private fun settle() {
        runBlocking {
            repeat(20) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                delay(10)
            }
        }
    }
}
