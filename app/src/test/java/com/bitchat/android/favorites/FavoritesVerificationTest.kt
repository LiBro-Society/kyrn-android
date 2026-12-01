package com.bitchat.android.favorites

import android.content.Context
import android.os.Build
import com.bitchat.android.courier.CourierDepositPolicy
import com.bitchat.android.identity.SecureIdentityStateManager
import com.bitchat.android.favorites.FavoritesPersistenceService
import com.bitchat.android.kaspa.core.KaspaPeerDirectory
import com.bitchat.android.mesh.MessageHandler
import com.bitchat.android.mesh.MessageHandlerDelegate
import com.bitchat.android.mesh.MeshService
import com.bitchat.android.mesh.PeerInfo
import com.bitchat.android.model.IdentityAnnouncement
import com.bitchat.android.model.LocalAccountBinding
import com.bitchat.android.model.NoisePayload
import com.bitchat.android.model.NoisePayloadType
import com.bitchat.android.model.RoutedPacket
import com.bitchat.android.noise.AuthenticatedNoiseSession
import com.bitchat.android.noise.NoiseDecryptionResult
import com.bitchat.android.noise.NoisePeerIdentity
import com.bitchat.android.nostr.NostrTransport
import com.bitchat.android.protocol.BitchatPacket
import com.bitchat.android.protocol.MessageType
import com.bitchat.android.protocol.SpecialRecipients
import com.bitchat.android.services.ContactDirectory
import com.bitchat.android.services.ContactIdentityResolver
import com.bitchat.android.services.InMemoryConversationStorageCipher
import com.bitchat.android.services.MessageRouter
import com.bitchat.android.services.VerifiedAccountBindings
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.P], manifest = Config.NONE)
class FavoritesVerificationTest {

    private lateinit var app: Context
    private var outboxDbName: String? = null
    private val attackerNoiseKey = ByteArray(32) { 0x3A }
    private val attackerPeerId = NoisePeerIdentity.derivePeerID(attackerNoiseKey)!!
    private val victimHex = "11".repeat(32)
    private val victimNpub = ContactIdentityResolver.npubFromHex(victimHex)!!
    private val attackerHex = "22".repeat(32)
    private val attackerNpub = ContactIdentityResolver.npubFromHex(attackerHex)!!

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        outboxDbName = null
        FavoritesPersistenceService.resetForTests()
        VerifiedAccountBindings.wipe(app)
        val prefs = app.getSharedPreferences("fav-verify-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        val testIdentityManager = SecureIdentityStateManager(prefs, testOnly = true)
        FavoritesPersistenceService.secureStateProviderForTests = { testIdentityManager }
        ContactDirectory.identityManagerProvider = { testIdentityManager }
        FavoritesPersistenceService.initialize(app)
        ContactDirectory.initialize(app) { null }
    }

    @After
    fun tearDown() {
        MessageRouter.resetForTesting()
        MessageRouter.disableSchedulerForTesting = false
        MessageRouter.outboxDbNameForTesting = null
        MessageRouter.storageCipherForTesting = null
        MessageRouter.canSendViaNostrOverrideForTesting = null
        ContactDirectory.identityManagerProvider = { SecureIdentityStateManager(it) }
        outboxDbName?.let { app.deleteDatabase(it) }
        outboxDbName = null
        FavoritesPersistenceService.resetForTests()
        VerifiedAccountBindings.wipe(app)
    }

    @Test
    fun `unverified claimed npub in mesh FAVORITED is never stored and legacy claims are ignored on read`() = runBlocking {
        // 1. Even if an older version persisted a claimed npub (e.g. direct store or legacy DB),
        // read-side verification must refuse it across FavoritesPersistenceService, ContactDirectory,
        // NostrTransport, MessageRouter, and CourierDepositPolicy.
        FavoritesPersistenceService.shared.updateFavoriteStatus(attackerNoiseKey, "Attacker", isFavorite = true)
        FavoritesPersistenceService.shared.updatePeerFavoritedUs(attackerNoiseKey, true)
        FavoritesPersistenceService.shared.updateNostrPublicKey(attackerNoiseKey, victimNpub)
        FavoritesPersistenceService.shared.updateNostrPublicKeyForPeerID(attackerPeerId, victimNpub)

        assertNull(FavoritesPersistenceService.shared.findNostrPubkey(attackerNoiseKey))
        assertNull(FavoritesPersistenceService.shared.findNostrPubkeyForPeerID(attackerPeerId))
        assertNull(FavoritesPersistenceService.shared.findNoiseKey(victimNpub))
        assertNull(FavoritesPersistenceService.shared.findPeerIDForNostrPubkey(victimNpub))
        assertNull(ContactDirectory.resolve(attackerPeerId).nostrPubkey)
        assertNull(NostrTransport.getInstance(app).resolveNostrPublicKeyForTest(attackerPeerId))

        // MessageRouter must refuse Nostr DM routing when the claimed npub is unverified.
        val mesh = mock<MeshService>()
        whenever(mesh.myPeerID).thenReturn("0011223344556677")
        whenever(mesh.getPeerInfo(attackerPeerId)).thenReturn(null)
        whenever(mesh.hasEstablishedSession(attackerPeerId)).thenReturn(false)
        MessageRouter.disableSchedulerForTesting = true
        val dbName = "fav-verify-outbox-${UUID.randomUUID()}.db"
        outboxDbName = dbName
        MessageRouter.outboxDbNameForTesting = dbName
        MessageRouter.storageCipherForTesting = InMemoryConversationStorageCipher()
        MessageRouter.resetForTesting()
        val router = MessageRouter.getInstance(app, mesh)
        assertFalse(router.canSendViaNostrForTest(attackerPeerId))

        // CourierDepositPolicy must not elevate tier based on an unverified claimed npub.
        val tier = CourierDepositPolicy.classifyTier(
            depositorNoiseKey = attackerNoiseKey,
            boundNostrPubkeyHex = null,
            favoriteNostrPubkeyBech32 = FavoritesPersistenceService.shared.findNostrPubkey(attackerNoiseKey),
            isVerifiedNearby = false,
            isMutualFavorite = { false },
            isMutualNostrFollow = { it.equals(victimHex, ignoreCase = true) }
        )
        assertNull(tier)

        // 2. Now reset and simulate an inbound mesh [FAVORITED]:victimNpub from a peer WITHOUT 0xE2/0xE3 binding.
        FavoritesPersistenceService.wipe(app)
        val handler = MessageHandler("0011223344556677", app)
        val delegate = mock<MessageHandlerDelegate>()
        handler.delegate = delegate
        val peerInfo = PeerInfo(
            id = attackerPeerId,
            nickname = "Attacker",
            isConnected = true,
            isDirectConnection = true,
            noisePublicKey = attackerNoiseKey,
            signingPublicKey = ByteArray(32) { 0x0A },
            isVerifiedNickname = false,
            lastSeen = 1_000L,
            boundNostrPubkeyHex = attackerHex // bound to attackerHex, NOT victimNpub!
        )
        whenever(delegate.getPeerInfo(attackerPeerId)).thenReturn(peerInfo)
        whenever(delegate.getPeerNickname(attackerPeerId)).thenReturn("Attacker")
        val pmPlaintext = com.bitchat.android.model.PrivateMessagePacket("id-fav-1", "[FAVORITED]:$victimNpub").encode()!!
        val wrapped = NoisePayload(NoisePayloadType.PRIVATE_MESSAGE, pmPlaintext).encode()
        whenever(delegate.decryptFromPeer(any(), eq(attackerPeerId))).thenReturn(
            NoiseDecryptionResult(wrapped, AuthenticatedNoiseSession(attackerNoiseKey, ByteArray(32) { 0x55 }))
        )
        val pkt = BitchatPacket(
            version = 1u,
            type = MessageType.NOISE_ENCRYPTED.value,
            senderID = attackerPeerId.chunked(2).map { it.toInt(16).toByte() }.toByteArray(),
            recipientID = "0011223344556677".chunked(2).map { it.toInt(16).toByte() }.toByteArray(),
            timestamp = 1_000UL,
            payload = byteArrayOf(0x01),
            ttl = 7u
        )
        handler.handleNoiseEncrypted(RoutedPacket(pkt, attackerPeerId, "direct-link"))

        val stored = FavoritesPersistenceService.shared.getFavoriteStatus(attackerNoiseKey)
        assertNotNull(stored)
        assertTrue(stored!!.theyFavoritedUs)
        assertNull(stored.peerNostrPublicKey)
    }

    @Test
    fun `verified 0xE2_0xE3 binding allows mesh FAVORITED npub storage, routing, and wipe clears it`() = runBlocking {
        VerifiedAccountBindings.record(app, attackerNoiseKey, attackerHex)
        FavoritesPersistenceService.shared.updateFavoriteStatus(attackerNoiseKey, "Bob", isFavorite = true)

        val handler = MessageHandler("0011223344556677", app)
        val delegate = mock<MessageHandlerDelegate>()
        handler.delegate = delegate
        whenever(delegate.getPeerInfo(attackerPeerId)).thenReturn(
            PeerInfo(
                id = attackerPeerId,
                nickname = "Bob",
                isConnected = true,
                isDirectConnection = true,
                noisePublicKey = attackerNoiseKey,
                signingPublicKey = ByteArray(32) { 0x0A },
                isVerifiedNickname = true,
                lastSeen = 1_000L,
                boundNostrPubkeyHex = attackerHex
            )
        )
        whenever(delegate.getPeerNickname(attackerPeerId)).thenReturn("Bob")
        val pmPlaintext = com.bitchat.android.model.PrivateMessagePacket("id-fav-2", "[FAVORITED]:$attackerNpub").encode()!!
        val wrapped = NoisePayload(NoisePayloadType.PRIVATE_MESSAGE, pmPlaintext).encode()
        whenever(delegate.decryptFromPeer(any(), eq(attackerPeerId))).thenReturn(
            NoiseDecryptionResult(wrapped, AuthenticatedNoiseSession(attackerNoiseKey, ByteArray(32) { 0x55 }))
        )
        val pkt = BitchatPacket(
            version = 1u,
            type = MessageType.NOISE_ENCRYPTED.value,
            senderID = attackerPeerId.chunked(2).map { it.toInt(16).toByte() }.toByteArray(),
            recipientID = "0011223344556677".chunked(2).map { it.toInt(16).toByte() }.toByteArray(),
            timestamp = 1_000UL,
            payload = byteArrayOf(0x02),
            ttl = 7u
        )
        handler.handleNoiseEncrypted(RoutedPacket(pkt, attackerPeerId, "direct-link"))

        assertEquals(attackerNpub, FavoritesPersistenceService.shared.findNostrPubkey(attackerNoiseKey))
        assertEquals(attackerNpub, FavoritesPersistenceService.shared.findNostrPubkeyForPeerID(attackerPeerId))
        assertEquals(attackerNpub, ContactDirectory.resolve(attackerPeerId).nostrPubkey)
        assertNotNull(FavoritesPersistenceService.shared.findNoiseKey(attackerNpub))

        assertTrue(FavoritesPersistenceService.wipe(app))
        assertNull(FavoritesPersistenceService.shared.getFavoriteStatus(attackerNoiseKey))
        assertNull(FavoritesPersistenceService.shared.findNostrPubkey(attackerNoiseKey))
    }

    @Test
    fun `handleAnnounce does not persist bindings or Kaspa address before 0x21 proves Ed key`() = runBlocking {
        KaspaPeerDirectory.clearMemory()
        val signingKey = ByteArray(32) { 0x0A }
        val kaspaAddr = "kaspa:qqqsyqcyq5rqwzqfpg9scrgwpugpzysnzs23v9ccrydpk8qarc0jqsxdsp6jf"
        val handler = MessageHandler("0011223344556677", app)
        val delegate = mock<MessageHandlerDelegate>()
        handler.delegate = delegate
        whenever(delegate.verifyEd25519Signature(any(), any(), any())).thenReturn(true)
        whenever(delegate.getBroadcastRecipient()).thenReturn(SpecialRecipients.BROADCAST)
        whenever(delegate.updatePeerInfoFromVerifiedAnnouncement(any(), any(), any(), any(), any(), anyOrNull()))
            .thenReturn(true)

        val previousVerifier = LocalAccountBinding.verifier
        LocalAccountBinding.verifier = { _, _, _, _, _ -> attackerHex }
        try {
            val announce = IdentityAnnouncement(
                nickname = "Bob",
                noisePublicKey = attackerNoiseKey,
                signingPublicKey = signingKey,
                kaspaAddress = kaspaAddr
            )
            val pkt = BitchatPacket(
                version = 1u,
                type = MessageType.ANNOUNCE.value,
                senderID = attackerPeerId.chunked(2).map { it.toInt(16).toByte() }.toByteArray(),
                recipientID = SpecialRecipients.BROADCAST,
                timestamp = System.currentTimeMillis().toULong(),
                payload = announce.encode()!!,
                signature = ByteArray(64) { 0x01 },
                ttl = 7u
            )

            // 1. Pre-0x21: getAuthenticatedSigningKey returns null -> in-memory PeerInfo/pending only.
            whenever(delegate.getAuthenticatedSigningKey(any())).thenReturn(null)
            assertTrue(handler.handleAnnounce(RoutedPacket(pkt, attackerPeerId, "direct-link")))
            verify(delegate).setPeerBoundNostrPubkey(eq(attackerPeerId), eq(attackerHex), any())
            verify(delegate).recordPendingKaspaAddress(eq(attackerPeerId), eq(kaspaAddr), any())
            assertNull(VerifiedAccountBindings.accountForNoiseKey(app, attackerNoiseKey))
            assertNull(FavoritesPersistenceService.shared.findNostrPubkey(attackerNoiseKey))
            assertNull(KaspaPeerDirectory.addressFor(attackerPeerId))

            // 2. Post-0x21: getAuthenticatedSigningKey matches signingKey -> persists to all three stores.
            whenever(delegate.getAuthenticatedSigningKey(any())).thenReturn(signingKey)
            assertTrue(handler.handleAnnounce(RoutedPacket(pkt, attackerPeerId, "direct-link")))
            assertEquals(attackerHex, VerifiedAccountBindings.accountForNoiseKey(app, attackerNoiseKey))
            assertEquals(attackerNpub, FavoritesPersistenceService.shared.findNostrPubkey(attackerNoiseKey))
            assertEquals(kaspaAddr, KaspaPeerDirectory.addressFor(attackerPeerId))

            // 3. Subsequent 0x21-proven announce dropping 0xE2/0xE3 evicts persistent bindings.
            LocalAccountBinding.verifier = { _, _, _, _, _ -> null }
            assertTrue(handler.handleAnnounce(RoutedPacket(pkt, attackerPeerId, "direct-link")))
            assertNull(VerifiedAccountBindings.accountForNoiseKey(app, attackerNoiseKey))
            assertNull(FavoritesPersistenceService.shared.findNostrPubkey(attackerNoiseKey))
        } finally {
            LocalAccountBinding.verifier = previousVerifier
            KaspaPeerDirectory.clearMemory()
        }
    }
}
