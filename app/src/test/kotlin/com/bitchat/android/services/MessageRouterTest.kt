package com.bitchat.android.services

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import com.bitchat.android.identity.SecureIdentityStateManager
import com.bitchat.android.mesh.MeshService
import com.bitchat.android.mesh.PeerInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.P], manifest = Config.NONE)
class MessageRouterTest {

    private val myPeerID = "1111222233334444"
    private val peerID = "aaaabbbbccccdddd"
    private val noiseKey = ByteArray(32) { 0x0B }

    private lateinit var mesh: MeshService
    private lateinit var router: MessageRouter
    private lateinit var outboxDbName: String
    private lateinit var outboxCipher: InMemoryConversationStorageCipher
    private var fakeTime = 1_000_000L
    private val expired = mutableListOf<String>()

    @Before
    fun setup() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences(
            "message-router-test-${UUID.randomUUID()}",
            Context.MODE_PRIVATE
        )
        val identityManager = SecureIdentityStateManager(prefs, testOnly = true)
        ContactDirectory.identityManagerProvider = { identityManager }

        mesh = mock()
        whenever(mesh.myPeerID).thenReturn(myPeerID)
        whenever(mesh.getPeerNicknames()).thenReturn(mapOf(peerID to "peer"))

        ContactDirectory.initialize(context) { mesh }

        fakeTime = 1_000_000L
        expired.clear()
        outboxDbName = "message-router-outbox-${UUID.randomUUID()}.db"
        outboxCipher = InMemoryConversationStorageCipher()

        MessageRouter.disableSchedulerForTesting = true
        MessageRouter.outboxDbNameForTesting = outboxDbName
        MessageRouter.storageCipherForTesting = outboxCipher
        MessageRouter.clockForTesting = { fakeTime }
        MessageRouter.resetForTesting()

        router = MessageRouter.getInstance(context, mesh)
        router.onMessageExpired = { expired.add(it) }
    }

    @After
    fun tearDown() {
        MessageRouter.resetForTesting()
        MessageRouter.disableSchedulerForTesting = false
        MessageRouter.outboxDbNameForTesting = null
        MessageRouter.storageCipherForTesting = null
        MessageRouter.clockForTesting = null
        MessageRouter.nostrForTesting = null
        MessageRouter.canSendViaNostrOverrideForTesting = null
        AppStateStore.clear()
        RuntimeEnvironment.getApplication().deleteDatabase(outboxDbName)
        ContactDirectory.identityManagerProvider = { SecureIdentityStateManager(it) }
    }

    @Test
    fun `queued message flushes after peer returns and session establishes`() {
        peerOffline()
        val result = router.sendPrivate("hello", peerID, "peer", "msg-1")

        assertEquals(MessageRouter.RouteResult.QUEUED, result)
        verify(mesh, never()).sendPrivateMessage(any(), any(), any(), anyOrNull())
        verify(mesh, never()).initiateNoiseHandshake(any())

        // Peer reappears without a session: handshake kicked immediately
        peerConnectedNoSession()
        router.onPeersUpdated(listOf(peerID))
        verify(mesh, times(1)).initiateNoiseHandshake(peerID)
        verify(mesh, never()).sendPrivateMessage(any(), any(), any(), anyOrNull())

        // Session established: queued message is sent
        peerReady()
        router.onSessionEstablished(peerID)
        verify(mesh, times(1)).sendPrivateMessage("hello", peerID, "peer", "msg-1")
    }

    @Test
    fun `scheduler retries handshake with capped backoff`() {
        peerConnectedNoSession()
        val result = router.sendPrivate("hello", peerID, "peer", "msg-1")
        assertEquals(MessageRouter.RouteResult.QUEUED, result)
        verify(mesh, times(1)).initiateNoiseHandshake(peerID) // immediate kick at enqueue
        clearInvocations(mesh)

        router.tickOutbox() // backoff (5s) not yet elapsed
        verify(mesh, never()).initiateNoiseHandshake(any())

        fakeTime += 6_000
        router.tickOutbox() // attempt 2, next in 15s
        verify(mesh, times(1)).initiateNoiseHandshake(peerID)

        fakeTime += 7_000
        router.tickOutbox() // too early
        verify(mesh, times(1)).initiateNoiseHandshake(peerID)

        fakeTime += 9_000
        router.tickOutbox() // attempt 3, next in 30s
        verify(mesh, times(2)).initiateNoiseHandshake(peerID)

        fakeTime += 31_000
        router.tickOutbox() // attempt 4, next in 60s
        verify(mesh, times(3)).initiateNoiseHandshake(peerID)

        fakeTime += 61_000
        router.tickOutbox() // attempt 5, capped at 60s
        verify(mesh, times(4)).initiateNoiseHandshake(peerID)
    }

    @Test
    fun `expired entries are dropped and reported`() {
        peerOffline()
        router.sendPrivate("old message", peerID, "peer", "msg-old")

        fakeTime += 86_400_001L
        router.tickOutbox()

        assertEquals(listOf("msg-old"), expired)

        // Nothing left to flush even when the peer becomes reachable
        peerReady()
        router.tickOutbox()
        verify(mesh, never()).sendPrivateMessage(any(), any(), any(), anyOrNull())
    }

    @Test
    fun `outbox cap evicts oldest and preserves order`() {
        peerOffline()
        repeat(101) { i ->
            router.sendPrivate("content-$i", peerID, "peer", "msg-$i")
        }

        assertEquals(listOf("msg-0"), expired)

        peerReady()
        router.onSessionEstablished(peerID)
        verify(mesh, times(100)).sendPrivateMessage(any(), eq(peerID), any(), any())
        verify(mesh, times(1)).sendPrivateMessage("content-1", peerID, "peer", "msg-1")
        verify(mesh, times(1)).sendPrivateMessage("content-100", peerID, "peer", "msg-100")
        verify(mesh, never()).sendPrivateMessage(eq("content-0"), any(), any(), anyOrNull())
    }

    @Test
    fun `peer reappearance without pending messages does not kick handshake`() {
        peerConnectedNoSession()
        router.onPeersUpdated(listOf(peerID))
        verify(mesh, never()).initiateNoiseHandshake(any())
    }

    @Test
    fun `established session flushes directly without handshake retry state`() {
        peerReady()
        val result = router.sendPrivate("direct", peerID, "peer", "msg-direct")
        assertEquals(MessageRouter.RouteResult.MESH, result)
        verify(mesh, times(1)).sendPrivateMessage("direct", peerID, "peer", "msg-direct")
        verify(mesh, never()).initiateNoiseHandshake(any())
    }

    @Test
    fun `scheduler stops with the mesh service and restarts on rebind`() {
        MessageRouter.disableSchedulerForTesting = false
        MessageRouter.resetForTesting()
        val context = RuntimeEnvironment.getApplication()
        val running = MessageRouter.getInstance(context, mesh)
        assertTrue(running.isSchedulerRunning)

        running.stopOutboxScheduler()
        assertFalse(running.isSchedulerRunning)

        val rebound = MessageRouter.getInstance(context, mesh)
        assertTrue(rebound.isSchedulerRunning)
    }

    @Test
    fun `clearAll clears pending outbox entries`() {
        peerOffline()
        router.sendPrivate("queued-1", peerID, "peer", "msg-1")
        router.clearAll()

        peerReady()
        router.onSessionEstablished(peerID)
        verify(mesh, never()).sendPrivateMessage(any(), any(), any(), anyOrNull())
    }

    @Test
    fun `queued message persists encrypted across router restart and flushes once`() {
        val context = RuntimeEnvironment.getApplication()
        peerOffline()
        val result = router.sendPrivate("secret offline dm", peerID, "alice", "persist-msg-1")
        assertEquals(MessageRouter.RouteResult.QUEUED, result)

        // Close active router so SQLite/WAL cleanly flushes, then verify ciphertext does not leak plaintext
        MessageRouter.resetForTesting()
        val dbFile = context.getDatabasePath(outboxDbName)
        assertTrue(dbFile.exists())
        SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.rawQuery(
                "SELECT payload_ciphertext FROM queued_outbox_messages WHERE message_id = ?",
                arrayOf("persist-msg-1")
            ).use { c ->
                assertTrue(c.moveToFirst())
                val cipherText = c.getBlob(0).toString(Charsets.ISO_8859_1)
                assertFalse(cipherText.contains("secret offline dm"))
                assertFalse(cipherText.contains("alice"))
            }
        }

        // Simulate process restart with same encrypted DB + storage key
        val restarted = MessageRouter.getInstance(context, mesh)
        peerReady()
        restarted.onSessionEstablished(peerID)
        verify(mesh, times(1)).sendPrivateMessage("secret offline dm", peerID, "alice", "persist-msg-1")

        // Second restart must not re-deliver already flushed message
        MessageRouter.resetForTesting()
        val restartedTwice = MessageRouter.getInstance(context, mesh)
        restartedTwice.onSessionEstablished(peerID)
        verify(mesh, times(1)).sendPrivateMessage("secret offline dm", peerID, "alice", "persist-msg-1")
    }

    @Test
    fun `clearAll removes persisted rows and rotates storage key across restart`() {
        val context = RuntimeEnvironment.getApplication()
        peerOffline()
        router.sendPrivate("panic wiped msg", peerID, "alice", "panic-msg-1")
        router.clearAll()

        MessageRouter.resetForTesting()
        val dbFile = context.getDatabasePath(outboxDbName)
        SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.rawQuery("SELECT COUNT(*) FROM queued_outbox_messages", null).use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(0, c.getInt(0))
            }
        }

        val restarted = MessageRouter.getInstance(context, mesh)
        peerReady()
        restarted.onSessionEstablished(peerID)
        verify(mesh, never()).sendPrivateMessage(any(), any(), any(), anyOrNull())
    }

    @Test
    fun `expired persisted outbox row is dropped on restart`() {
        val context = RuntimeEnvironment.getApplication()
        peerOffline()
        router.sendPrivate("stale dm", peerID, "alice", "stale-msg-1")

        fakeTime += 86_400_001L
        MessageRouter.resetForTesting()
        val restarted = MessageRouter.getInstance(context, mesh)

        peerReady()
        restarted.onSessionEstablished(peerID)
        verify(mesh, never()).sendPrivateMessage(any(), any(), any(), anyOrNull())

        MessageRouter.resetForTesting()
        val dbFile = context.getDatabasePath(outboxDbName)
        SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.rawQuery("SELECT COUNT(*) FROM queued_outbox_messages", null).use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(0, c.getInt(0))
            }
        }
    }

    @Test
    fun `mesh first skips nostr when delivery receipt arrives within 10s`() {
        val mockNostr: com.bitchat.android.nostr.NostrTransport = mock()
        MessageRouter.nostrForTesting = mockNostr
        MessageRouter.canSendViaNostrOverrideForTesting = { true }
        MessageRouter.resetForTesting()

        val context = RuntimeEnvironment.getApplication()
        val fallbackRouter = MessageRouter.getInstance(context, mesh)
        peerReady()

        val route = fallbackRouter.sendPrivate("mesh secret", peerID, "alice", "msg-ack-fast")
        assertEquals(MessageRouter.RouteResult.MESH, route)
        verify(mesh, times(1)).sendPrivateMessage("mesh secret", peerID, "alice", "msg-ack-fast")
        verify(mockNostr, never()).sendPrivateMessage(any(), any(), any(), any())

        fakeTime += 9_000L
        fallbackRouter.onMeshDeliveryReceiptReceived("msg-ack-fast")
        fakeTime += 5_000L
        fallbackRouter.tickOutbox(fakeTime)

        verify(mockNostr, never()).sendPrivateMessage(any(), any(), any(), any())
    }

    @Test
    fun `mesh first falls back to nostr once after 10s without receipt and late receipt changes nothing`() {
        val mockNostr: com.bitchat.android.nostr.NostrTransport = mock()
        MessageRouter.nostrForTesting = mockNostr
        MessageRouter.canSendViaNostrOverrideForTesting = { true }
        MessageRouter.resetForTesting()

        val context = RuntimeEnvironment.getApplication()
        val fallbackRouter = MessageRouter.getInstance(context, mesh)
        peerReady()

        val route = fallbackRouter.sendPrivate("fallback hello", peerID, "alice", "msg-fallback-1")
        assertEquals(MessageRouter.RouteResult.MESH, route)
        verify(mesh, times(1)).sendPrivateMessage("fallback hello", peerID, "alice", "msg-fallback-1")
        verify(mockNostr, never()).sendPrivateMessage(any(), any(), any(), any())

        fakeTime += 9_999L
        fallbackRouter.tickOutbox(fakeTime)
        verify(mockNostr, never()).sendPrivateMessage(any(), any(), any(), any())

        fakeTime += 1L
        fallbackRouter.tickOutbox(fakeTime)
        verify(mockNostr, times(1)).sendPrivateMessage(eq("fallback hello"), any(), eq("alice"), eq("msg-fallback-1"))

        // Late receipt and subsequent ticks do not send duplicates.
        fallbackRouter.onMeshDeliveryReceiptReceived("msg-fallback-1")
        fakeTime += 10_000L
        fallbackRouter.tickOutbox(fakeTime)
        verify(mockNostr, times(1)).sendPrivateMessage(eq("fallback hello"), any(), eq("alice"), eq("msg-fallback-1"))

        // Receiver deduplicates identical messageID arriving over both transports.
        val admissionDb = "fallback-admission-${UUID.randomUUID()}.db"
        val repo = ConversationRepository(
            context = context,
            dispatcher = kotlinx.coroutines.Dispatchers.Unconfined,
            databaseName = admissionDb,
            storageCipher = InMemoryConversationStorageCipher()
        )
        try {
            AppStateStore.setConversationRepositoryForTest(repo)
            AppStateStore.resumePrivateConversationsAfterPanic()
            AppStateStore.clear()
            val incoming = com.bitchat.android.model.BitchatMessage(
                id = "msg-fallback-1",
                sender = "alice",
                content = "fallback hello",
                timestamp = java.util.Date(fakeTime),
                isPrivate = true,
                senderPeerID = peerID
            )
            assertTrue(IncomingMessageAdmission.admitToAppState(incoming))
            assertFalse(IncomingMessageAdmission.admitToAppState(incoming))
        } finally {
            AppStateStore.clear()
            AppStateStore.setConversationRepositoryForTest(null)
            repo.closeForTest()
            context.deleteDatabase(admissionDb)
        }
    }

    @Test
    fun `sends over nostr immediately when mesh is not ready`() {
        val mockNostr: com.bitchat.android.nostr.NostrTransport = mock()
        MessageRouter.nostrForTesting = mockNostr
        MessageRouter.canSendViaNostrOverrideForTesting = { true }
        MessageRouter.resetForTesting()

        val context = RuntimeEnvironment.getApplication()
        val offlineMeshRouter = MessageRouter.getInstance(context, mesh)
        peerOffline()

        val route = offlineMeshRouter.sendPrivate("immediate nostr", peerID, "alice", "msg-nostr-now")
        assertEquals(MessageRouter.RouteResult.NOSTR, route)
        verify(mesh, never()).sendPrivateMessage(any(), any(), any(), any())
        verify(mockNostr, times(1)).sendPrivateMessage(eq("immediate nostr"), any(), eq("alice"), eq("msg-nostr-now"))
    }

    @Test
    fun `outbox flush uses mesh first and falls back to nostr after 10s without receipt`() {
        val mockNostr: com.bitchat.android.nostr.NostrTransport = mock()
        MessageRouter.nostrForTesting = mockNostr
        MessageRouter.canSendViaNostrOverrideForTesting = { false }
        MessageRouter.resetForTesting()

        val context = RuntimeEnvironment.getApplication()
        val flushRouter = MessageRouter.getInstance(context, mesh)
        peerOffline()

        assertEquals(MessageRouter.RouteResult.QUEUED, flushRouter.sendPrivate("queued pm", peerID, "alice", "msg-flush-1"))

        // Both mesh and Nostr become ready; flush must send mesh first without Nostr.
        peerReady()
        MessageRouter.canSendViaNostrOverrideForTesting = { true }
        flushRouter.flushOutboxFor(peerID)
        verify(mesh, times(1)).sendPrivateMessage("queued pm", peerID, "alice", "msg-flush-1")
        verify(mockNostr, never()).sendPrivateMessage(any(), any(), any(), any())

        fakeTime += 10_000L
        flushRouter.tickOutbox(fakeTime)
        verify(mockNostr, times(1)).sendPrivateMessage(eq("queued pm"), any(), eq("alice"), eq("msg-flush-1"))
    }

    private fun peerOffline() {
        whenever(mesh.getPeerInfo(peerID)).thenReturn(peerInfo(isConnected = false))
        whenever(mesh.hasEstablishedSession(peerID)).thenReturn(false)
    }

    private fun peerConnectedNoSession() {
        whenever(mesh.getPeerInfo(peerID)).thenReturn(peerInfo(isConnected = true))
        whenever(mesh.hasEstablishedSession(peerID)).thenReturn(false)
    }

    private fun peerReady() {
        whenever(mesh.getPeerInfo(peerID)).thenReturn(peerInfo(isConnected = true))
        whenever(mesh.hasEstablishedSession(peerID)).thenReturn(true)
    }

    private fun peerInfo(isConnected: Boolean) = PeerInfo(
        id = peerID,
        nickname = "peer",
        isConnected = isConnected,
        isDirectConnection = true,
        noisePublicKey = noiseKey,
        signingPublicKey = ByteArray(32) { 0x0A },
        isVerifiedNickname = false,
        lastSeen = System.currentTimeMillis()
    )
}
