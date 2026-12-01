package com.bitchat.android.circles

import android.app.Application
import android.content.Context
import android.os.Build
import com.bitchat.android.feed.FeedAccount
import com.bitchat.android.feed.FeedDatabase
import com.bitchat.android.feed.FeedKeys
import com.bitchat.android.feed.FeedNetwork
import com.bitchat.android.feed.ProfileMetadata
import com.bitchat.android.gateway.GatewayService
import com.bitchat.android.identity.SecureIdentityStateManager
import com.bitchat.android.nostr.GeohashRepository
import com.bitchat.android.nostr.NostrDirectMessageHandler
import com.bitchat.android.nostr.NostrEmbeddedBitChat
import com.bitchat.android.nostr.NostrEvent
import com.bitchat.android.nostr.NostrIdentity
import com.bitchat.android.nostr.NostrKind
import com.bitchat.android.nostr.NostrProtocol
import com.bitchat.android.protocol.NostrCarrierPacket
import com.bitchat.android.services.AppStateStore
import com.bitchat.android.services.ConversationRepository
import com.bitchat.android.services.InMemoryConversationStorageCipher
import com.bitchat.android.services.SeenMessageStore
import com.bitchat.android.shell.DmMessage
import com.bitchat.android.shell.DmRoute
import com.bitchat.android.shell.MergedConversation
import com.bitchat.android.shell.acceptedRecentDmPubkeys
import com.bitchat.android.ui.ChatState
import com.bitchat.android.ui.DataManager
import com.bitchat.android.ui.MessageManager
import com.bitchat.android.ui.NoiseSessionDelegate
import com.bitchat.android.ui.PrivateChatManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.P], manifest = Config.NONE)
@OptIn(ExperimentalCoroutinesApi::class)
class CircleProtocolTest {

    private lateinit var app: Application
    private lateinit var scope: CoroutineScope
    private lateinit var testDbName: String
    private lateinit var testDb: CircleDatabase
    private lateinit var conversationDbName: String
    private lateinit var conversationRepository: ConversationRepository

    private fun hexKey(seed: Int): String = "%064x".format(seed)

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        app = RuntimeEnvironment.getApplication()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        AppStateStore.clear()
        FeedNetwork.offlineForTests = true

        val testSecPrefs = app.getSharedPreferences("circles_test_sec_${UUID.randomUUID()}", Context.MODE_PRIVATE)
        testSecPrefs.edit().clear().commit()
        app.getSharedPreferences("feed_account", Context.MODE_PRIVATE).edit().clear().commit()
        FeedAccount.secureProvider = { SecureIdentityStateManager(testSecPrefs, testOnly = true) }
        FeedAccount.resetForTests()

        testDbName = "circles-test-${UUID.randomUUID()}.db"
        testDb = CircleDatabase.createForTest(app, testDbName)
        CircleService.resetForTests()
        CircleService.databaseProviderForTests = { testDb }

        conversationDbName = "circles-dm-test-${UUID.randomUUID()}.db"
        conversationRepository = ConversationRepository(
            context = app,
            dispatcher = Dispatchers.Unconfined,
            databaseName = conversationDbName,
            storageCipher = InMemoryConversationStorageCipher()
        )
        AppStateStore.setConversationRepositoryForTest(conversationRepository)
    }

    @After
    fun tearDown() {
        CircleService.resetForTests()
        runCatching { testDb.close() }
        app.deleteDatabase(testDbName)

        AppStateStore.clear()
        AppStateStore.setConversationRepositoryForTest(null)
        conversationRepository.closeForTest()
        app.deleteDatabase(conversationDbName)

        FeedAccount.resetForTests()
        FeedAccount.secureProvider = null
        FeedNetwork.offlineForTests = false
        scope.cancel()
        Dispatchers.resetMain()
    }

    private fun activateAccount(identity: NostrIdentity) {
        val parsed = FeedKeys.parsePrivateKey(identity.privateKeyHex) as FeedKeys.ParseResult.Ok
        assertTrue(FeedAccount.importKey(app, parsed))
        assertEquals(identity.publicKeyHex.lowercase(), FeedAccount.state.value.publicKeyHex)
    }

    @Test
    fun deterministicCircleIdIgnoresOrderCaseDuplicatesAndEnforces3To15Bounds() {
        val a = hexKey(1)
        val b = hexKey(2)
        val c = hexKey(3)
        val d = hexKey(4)

        val id1 = CircleProtocol.computeCircleId(listOf(a, b, c))
        val id2 = CircleProtocol.computeCircleId(listOf(c.uppercase(), a, b, a, b))
        assertNotNull(id1)
        assertEquals(64, id1!!.length)
        assertEquals(id1, id2)

        val idDifferent = CircleProtocol.computeCircleId(listOf(a, b, d))
        assertNotNull(idDifferent)
        assertNotEquals(id1, idDifferent)

        // Bounds: < 3 rejected, 3..15 accepted, > 15 rejected
        assertNull(CircleProtocol.computeCircleId(emptyList()))
        assertNull(CircleProtocol.computeCircleId(listOf(a)))
        assertNull(CircleProtocol.computeCircleId(listOf(a, b)))
        assertNull(CircleProtocol.computeCircleId(listOf(a, b, "not-valid-hex")))

        val fifteen = (1..15).map(::hexKey)
        assertNotNull(CircleProtocol.computeCircleId(fifteen))

        val sixteen = (1..16).map(::hexKey)
        assertNull(CircleProtocol.computeCircleId(sixteen))
    }

    @Test
    fun nip17GroupPrivateMessageWrapsAndUnwrapsForEveryMemberPlusSelfCopy() {
        val alice = NostrIdentity.generate()
        val bob = NostrIdentity.generate()
        val carol = NostrIdentity.generate()
        val outsider = NostrIdentity.generate()

        val createdAt = (System.currentTimeMillis() / 1000L).toInt()
        val group = NostrProtocol.createGroupPrivateMessage(
            content = "Meet at the ridge at 6pm",
            recipientPubkeys = listOf(bob.publicKeyHex, carol.publicKeyHex),
            senderIdentity = alice,
            subject = "Trail Crew",
            replyToId = null,
            createdAtSec = createdAt
        )

        // 2 other recipients + 1 self-copy = 3 gift wraps
        assertEquals(3, group.giftWraps.size)
        val expectedCircleId = CircleProtocol.computeCircleId(
            listOf(alice.publicKeyHex, bob.publicKeyHex, carol.publicKeyHex)
        )
        assertNotNull(expectedCircleId)

        val byTarget = group.giftWraps.toMap()
        assertTrue(byTarget.containsKey(alice.publicKeyHex.lowercase()))
        assertTrue(byTarget.containsKey(bob.publicKeyHex.lowercase()))
        assertTrue(byTarget.containsKey(carol.publicKeyHex.lowercase()))

        // Every member (including self) decrypts identical canonical rumor & circleId.
        for (member in listOf(alice, bob, carol)) {
            val wrap = byTarget[member.publicKeyHex.lowercase()]!!
            assertEquals(NostrKind.GIFT_WRAP, wrap.kind)
            val decrypted = NostrProtocol.decryptPrivateMessageRumor(wrap, member)
            assertNotNull("Member should decrypt own gift wrap", decrypted)
            assertEquals(group.rumor.id, decrypted!!.id)
            assertEquals(NostrKind.DIRECT_MESSAGE, decrypted.kind)
            assertEquals("Meet at the ridge at 6pm", decrypted.content)

            val parsed = CircleProtocol.parseIncomingRumor(
                geohash = "",
                rumor = decrypted,
                identityPubkeyHex = member.publicKeyHex,
                activeAccountPubkeyHex = member.publicKeyHex
            )
            assertNotNull(parsed)
            assertEquals(expectedCircleId, parsed!!.circleId)
            assertEquals("Trail Crew", parsed.subject)
            assertNull(parsed.replyToId)
        }

        // Outsider cannot decrypt any member's wrap.
        val bobWrap = byTarget[bob.publicKeyHex.lowercase()]!!
        assertNull(NostrProtocol.decryptPrivateMessageRumor(bobWrap, outsider))
    }

    @Test
    fun threadedRepliesPreserveParentEventTagAndRejectSelfReplyLoop() {
        val alice = NostrIdentity.generate()
        val bob = NostrIdentity.generate()
        val carol = NostrIdentity.generate()

        val root = NostrProtocol.createGroupPrivateMessage(
            content = "Bring rain gear",
            recipientPubkeys = listOf(bob.publicKeyHex, carol.publicKeyHex),
            senderIdentity = alice,
            subject = "Trail Crew"
        )
        val reply = NostrProtocol.createGroupPrivateMessage(
            content = "Got extra ponchos!",
            recipientPubkeys = listOf(alice.publicKeyHex, carol.publicKeyHex),
            senderIdentity = bob,
            subject = "Trail Crew",
            replyToId = root.rumor.id
        )

        val aliceWrap = reply.giftWraps.first { it.first == alice.publicKeyHex.lowercase() }.second
        val decrypted = NostrProtocol.decryptPrivateMessageRumor(aliceWrap, alice)!!
        val parsed = CircleProtocol.parseIncomingRumor(
            geohash = "",
            rumor = decrypted,
            identityPubkeyHex = alice.publicKeyHex,
            activeAccountPubkeyHex = alice.publicKeyHex
        )
        assertNotNull(parsed)
        assertEquals(root.rumor.id, parsed!!.replyToId)

        // Self-reply loop (e tag pointing to the rumor's own ID) is stripped while valid parent IDs pass.
        val selfId = hexKey(70)
        val parentId = hexKey(71)
        assertNull(
            CircleProtocol.extractReplyToId(
                tags = listOf(listOf("e", selfId)),
                selfEventId = selfId
            )
        )
        assertEquals(
            parentId,
            CircleProtocol.extractReplyToId(
                tags = listOf(listOf("e", selfId), listOf("e", parentId)),
                selfEventId = selfId
            )
        )
        assertNull(
            CircleProtocol.extractReplyToId(
                tags = listOf(listOf("e", "not-valid-hex")),
                selfEventId = selfId
            )
        )
    }

    @Test
    fun requiredNameEnforcedOnCreationAndExternalFallbackNameUsedWhenSubjectMissing() {
        val alice = NostrIdentity.generate()
        val bob = NostrIdentity.generate()
        val carol = NostrIdentity.generate()
        val owner = alice.publicKeyHex.lowercase()

        // Blank or whitespace name MUST be rejected (no auto-name on create).
        assertNull(CircleService.createCircle(app, "", listOf(bob.publicKeyHex, carol.publicKeyHex), owner))
        assertNull(CircleService.createCircle(app, "   \n\t ", listOf(bob.publicKeyHex, carol.publicKeyHex), owner))
        // Too few others (1) rejected
        assertNull(CircleService.createCircle(app, "Duo", listOf(bob.publicKeyHex), owner))

        // Valid name + 2 others succeeds
        val created = CircleService.createCircle(app, "Family", listOf(bob.publicKeyHex, carol.publicKeyHex), owner)
        assertNotNull(created)
        assertEquals("Family", created!!.name)
        assertEquals(3, created.members.size)

        // External client omits `subject`: fallback joins other members' names cleanly
        val externalRumor = NostrEvent(
            pubkey = bob.publicKeyHex.lowercase(),
            createdAt = (System.currentTimeMillis() / 1000L).toInt(),
            kind = NostrKind.DIRECT_MESSAGE,
            tags = listOf(
                listOf("p", alice.publicKeyHex.lowercase()),
                listOf("p", carol.publicKeyHex.lowercase())
            ),
            content = "Hey from another client"
        )
        val externalOwner = hexKey(99)
        val extCircle = Circle(
            circleId = CircleProtocol.computeCircleId(
                listOf(externalOwner, bob.publicKeyHex, carol.publicKeyHex)
            )!!,
            ownerPubkey = externalOwner,
            name = "",
            members = CircleProtocol.normalizePubkeys(listOf(externalOwner, bob.publicKeyHex, carol.publicKeyHex)),
            creatorPubkey = bob.publicKeyHex.lowercase(),
            accepted = true,
            createdAt = externalRumor.createdAt,
            lastActivityAt = externalRumor.createdAt
        )
        val profiles = mapOf(
            bob.publicKeyHex.lowercase() to ProfileMetadata.parse("""{"name":"Bob"}""")!!,
            carol.publicKeyHex.lowercase() to ProfileMetadata.parse("""{"name":"Carol"}""")!!
        )
        val display = CircleService.displayNameFor(extCircle, profiles)
        assertTrue(display.contains("Bob"))
        assertTrue(display.contains("Carol"))
    }

    @Test
    fun failClosedEligibilityRejectsGeohashNonKind14PaymentTagsAndOutsiderRumors() {
        val alice = hexKey(10)
        val bob = hexKey(11)
        val carol = hexKey(12)
        val dave = hexKey(13)
        val now = (System.currentTimeMillis() / 1000L).toInt()

        val validGroupRumor = NostrEvent(
            pubkey = bob,
            createdAt = now,
            kind = NostrKind.DIRECT_MESSAGE,
            tags = listOf(listOf("p", alice), listOf("p", carol), listOf("subject", "Crew")),
            content = "Hello crew"
        )

        // Valid baseline passes
        assertTrue(CircleProtocol.isEligibleCircleRumor("", validGroupRumor, alice, alice))

        // Geohash non-empty rejected
        assertFalse(CircleProtocol.isEligibleCircleRumor("u4pruydqqvj", validGroupRumor, alice, alice))

        // Non-kind-14 rejected
        assertFalse(
            CircleProtocol.isEligibleCircleRumor("", validGroupRumor.copy(kind = NostrKind.TEXT_NOTE), alice, alice)
        )

        // Kaspa payment tag rejected
        val paymentRumor = validGroupRumor.copy(
            tags = validGroupRumor.tags + listOf(listOf("kaspa_txid", hexKey(55)))
        )
        assertFalse(CircleProtocol.isEligibleCircleRumor("", paymentRumor, alice, alice))

        // Active account not in participant set rejected
        assertFalse(CircleProtocol.isEligibleCircleRumor("", validGroupRumor, dave, dave))

        // Identity != active account rejected
        assertFalse(CircleProtocol.isEligibleCircleRumor("", validGroupRumor, alice, dave))

        // 1-on-1 DM (2 participants) rejected
        val oneOnOne = validGroupRumor.copy(tags = listOf(listOf("p", alice)))
        assertFalse(CircleProtocol.isEligibleCircleRumor("", oneOnOne, alice, alice))

        // Legacy bitchat1: transport payload rejected
        val bitchatPayload = validGroupRumor.copy(content = "bitchat1:abc123")
        assertFalse(CircleProtocol.isEligibleCircleRumor("", bitchatPayload, alice, alice))

        // Oversized (> 2000 chars) rejected
        val oversized = validGroupRumor.copy(content = "x".repeat(CircleProtocol.MAX_CONTENT_CHARS + 1))
        assertFalse(CircleProtocol.isEligibleCircleRumor("", oversized, alice, alice))
    }

    @Test
    fun friendAutoAcceptVsStrangerInviteAndQuietLeaveLifecycle() {
        val alice = NostrIdentity.generate()
        val friend = NostrIdentity.generate()
        val stranger = NostrIdentity.generate()
        val member3 = NostrIdentity.generate()
        val owner = alice.publicKeyHex.lowercase()
        val now = (System.currentTimeMillis() / 1000L).toInt()

        // 1. Incoming from known friend -> auto-accepted, bumps unread
        val friendRumor = NostrEvent(
            pubkey = friend.publicKeyHex.lowercase(),
            createdAt = now,
            kind = NostrKind.DIRECT_MESSAGE,
            tags = listOf(
                listOf("p", owner),
                listOf("p", member3.publicKeyHex.lowercase()),
                listOf("subject", "Friends")
            ),
            content = "Dinner tonight?"
        )
        assertTrue(
            CircleService.onIncomingRumor(
                context = app,
                geohash = "",
                rumor = friendRumor,
                identityPubkeyHex = owner,
                activeAccountPubkeyHex = owner,
                isKnownSenderOverride = true
            )
        )
        assertEquals(1, CircleService.circles.value.size)
        assertEquals(0, CircleService.invites.value.size)
        assertEquals(1, CircleService.totalUnreadCount.value)

        val friendCircleId = CircleService.circles.value.first().circleId

        // Mute suppresses totalUnreadCount
        assertTrue(CircleService.setMuted(app, friendCircleId, true, owner))
        assertEquals(0, CircleService.totalUnreadCount.value)
        assertTrue(CircleService.setMuted(app, friendCircleId, false, owner))
        assertEquals(1, CircleService.totalUnreadCount.value)

        // Rename locally works; markRead clears unread
        assertTrue(CircleService.renameCircle(app, friendCircleId, "Friday Crew", owner))
        assertEquals("Friday Crew", CircleService.circles.value.first().name)
        CircleService.markRead(app, friendCircleId, owner)
        assertEquals(0, CircleService.totalUnreadCount.value)

        // 2. Incoming from stranger -> stored as unaccepted invite, totalUnreadCount stays 0
        val strangerRumor = NostrEvent(
            pubkey = stranger.publicKeyHex.lowercase(),
            createdAt = now + 10,
            kind = NostrKind.DIRECT_MESSAGE,
            tags = listOf(
                listOf("p", owner),
                listOf("p", member3.publicKeyHex.lowercase()),
                listOf("subject", "Unknown Group")
            ),
            content = "Check this out"
        )
        assertTrue(
            CircleService.onIncomingRumor(
                context = app,
                geohash = "",
                rumor = strangerRumor,
                identityPubkeyHex = owner,
                activeAccountPubkeyHex = owner,
                isKnownSenderOverride = false
            )
        )
        assertEquals(1, CircleService.circles.value.size)
        assertEquals(1, CircleService.invites.value.size)
        assertEquals(0, CircleService.totalUnreadCount.value)

        val inviteId = CircleService.invites.value.first().circleId
        assertTrue(CircleService.acceptInvite(app, inviteId, owner))
        assertEquals(2, CircleService.circles.value.size)
        assertEquals(0, CircleService.invites.value.size)

        // 3. Leave quietly erases local copy and ignores subsequent remote posts without leaking
        assertTrue(CircleService.leaveCircle(app, inviteId, owner))
        assertEquals(1, CircleService.circles.value.size)
        assertTrue(CircleService.messagesByCircle.value[inviteId].isNullOrEmpty())

        val afterLeave = strangerRumor.copy(createdAt = now + 20, content = "Still there?")
        assertTrue(
            CircleService.onIncomingRumor(
                context = app,
                geohash = "",
                rumor = afterLeave,
                identityPubkeyHex = owner,
                activeAccountPubkeyHex = owner,
                isKnownSenderOverride = false
            )
        )
        assertEquals(1, CircleService.circles.value.size)
        assertEquals(0, CircleService.invites.value.size)
        assertTrue(CircleService.messagesByCircle.value[inviteId].isNullOrEmpty())
    }

    @Test
    fun circleGiftWrapsNeverLeakIntoOneOnOneDmsAndSendPostNeverPublishesKind1() {
        val alice = NostrIdentity.generate()
        val bob = NostrIdentity.generate()
        val carol = NostrIdentity.generate()
        activateAccount(alice)

        val state = ChatState(scope).apply { setNickname("alice") }
        val dataManager = DataManager(app)
        val messageManager = MessageManager(state)
        val privateChatManager = PrivateChatManager(
            state = state,
            messageManager = messageManager,
            dataManager = dataManager,
            noiseSessionDelegate = mock<NoiseSessionDelegate>()
        )
        val seenStore = mock<SeenMessageStore>()
        whenever(seenStore.hasDelivered(any())).thenReturn(true)
        whenever(seenStore.hasBeenReadLocally(any())).thenReturn(false)

        val handler = NostrDirectMessageHandler(
            application = app,
            state = state,
            privateChatManager = privateChatManager,
            updateDeliveryStatus = { _, _ -> },
            scope = scope,
            repo = GeohashRepository(app, state, dataManager, scope),
            dataManager = dataManager,
            seenStoreProvider = { seenStore }
        )

        // 1. Bob sends a Circle message to Alice & Carol -> arrives in NostrDirectMessageHandler.onGiftWrap
        val groupMsg = NostrProtocol.createGroupPrivateMessage(
            content = "Secret family update",
            recipientPubkeys = listOf(alice.publicKeyHex, carol.publicKeyHex),
            senderIdentity = bob,
            subject = "Family"
        )
        val aliceWrap = groupMsg.giftWraps.first { it.first == alice.publicKeyHex.lowercase() }.second
        handler.onGiftWrap(aliceWrap, "", alice)

        // Must be routed to CircleService (as invite since Bob isn't followed) and NEVER leak into 1-on-1 DMs!
        assertEquals(1, CircleService.invites.value.size)
        val circleId = CircleService.invites.value.first().circleId
        val msgs = CircleService.messagesByCircle.value[circleId].orEmpty()
        assertEquals(1, msgs.size)
        assertEquals("Secret family update", msgs.first().content)
        assertTrue(state.getPrivateChatsValue().isEmpty())
        assertTrue(AppStateStore.privateMessages.value.isEmpty())

        // 2. Accept and send a reply via CircleService: only kind 1059 gift wraps are dispatched; zero kind 1!
        assertTrue(CircleService.acceptInvite(app, circleId))
        val dispatched = mutableListOf<Pair<String, NostrEvent>>()
        CircleService.identityProviderForTests = { alice }
        CircleService.giftWrapDispatcherForTests = { _, target, ev -> dispatched.add(target to ev) }

        val reply = CircleService.sendReply(app, circleId, msgs.first().id, "Sounds great!")
        assertNotNull(reply)
        assertEquals(3, dispatched.size)
        assertTrue(dispatched.all { (_, ev) -> ev.kind == NostrKind.GIFT_WRAP })
        assertTrue(FeedNetwork.posts.value.isEmpty())
        assertTrue(FeedDatabase.getInstance(app).getCachedPosts().isEmpty())

        // 3. Regular 1-on-1 bitchat DM still enters 1-on-1 DMs and never enters Circles
        val dmContent = requireNotNull(
            NostrEmbeddedBitChat.encodePMForNostrNoRecipient("Normal DM", "dm-msg-1")
        )
        val dmWrap = NostrProtocol.createPrivateMessage(dmContent, alice.publicKeyHex, bob).first()
        handler.onGiftWrap(dmWrap, "", alice)

        assertEquals(1, CircleService.circles.value.size)
        assertEquals(0, CircleService.invites.value.size)
        assertTrue(state.getPrivateChatsValue().values.flatten().any { it.content == "Normal DM" })
    }

    @Test
    fun strictOwnerScopingCapsAndPanicWipe() = runBlocking {
        val ownerA = hexKey(101)
        val ownerB = hexKey(102)
        val m1 = hexKey(201)
        val m2 = hexKey(202)
        val now = (System.currentTimeMillis() / 1000L).toInt()

        // Blank/invalid owner fails closed
        assertNull(CircleService.createCircle(app, "Bad", listOf(m1, m2), ownerPubkeyOverride = ""))
        assertTrue(testDb.getCircles("").isEmpty())
        assertTrue(testDb.getCircles("not-hex").isEmpty())

        // Owner A creates a Circle; Owner B cannot see it
        val circleA = CircleService.createCircle(app, "OwnerA Group", listOf(m1, m2), ownerPubkeyOverride = ownerA)!!
        assertEquals(1, testDb.getCircles(ownerA).size)
        assertTrue(testDb.getCircles(ownerB).isEmpty())

        val circleB = CircleService.createCircle(app, "OwnerB Group", listOf(m1, m2), ownerPubkeyOverride = ownerB)!!
        assertEquals(1, testDb.getCircles(ownerB).size)

        // Message cap: inserting 210 messages into circleA retains exactly 200 newest
        for (i in 1..210) {
            val msg = CircleMessage(
                id = hexKey(1000 + i),
                circleId = circleA.circleId,
                ownerPubkey = ownerA,
                senderPubkey = ownerA,
                content = "msg $i",
                createdAt = now + i
            )
            assertTrue(testDb.insertMessageIfAbsent(ownerA, msg, incrementUnread = false))
        }
        val storedMsgs = testDb.getMessages(ownerA, circleA.circleId)
        assertEquals(CircleProtocol.MAX_MESSAGES_PER_CIRCLE, storedMsgs.size)
        assertEquals("msg 210", storedMsgs.first().content)

        // Circle cap: fill ownerA to 50 accepted circles, then verify a stranger invite CANNOT evict them
        for (i in 1 until CircleProtocol.MAX_CIRCLES_PER_OWNER) {
            val c = CircleService.createCircle(
                app,
                "Circle $i",
                listOf(hexKey(3000 + i), hexKey(4000 + i)),
                ownerPubkeyOverride = ownerA
            )
            assertNotNull(c)
        }
        assertEquals(CircleProtocol.MAX_CIRCLES_PER_OWNER, testDb.getCircles(ownerA).size)

        val spamMembers = CircleProtocol.normalizePubkeys(listOf(ownerA, hexKey(9001), hexKey(9002)))
        val spamCircle = Circle(
            circleId = CircleProtocol.computeCircleId(spamMembers)!!,
            ownerPubkey = ownerA,
            name = "Spam Invite",
            members = spamMembers,
            creatorPubkey = hexKey(9001),
            accepted = false,
            createdAt = now + 999,
            lastActivityAt = now + 999
        )
        assertFalse(testDb.upsertCircle(spamCircle))
        assertEquals(CircleProtocol.MAX_CIRCLES_PER_OWNER, testDb.getCircles(ownerA).size)
        assertTrue(testDb.getCircles(ownerA).all { it.accepted })

        // clearOtherOwners(ownerB) wipes ownerA while preserving ownerB
        CircleService.clearOtherOwners(app, ownerB)
        assertTrue(testDb.getCircles(ownerA).isEmpty())
        assertTrue(testDb.getMessages(ownerA, circleA.circleId).isEmpty())
        assertEquals(1, testDb.getCircles(ownerB).size)
        assertEquals(circleB.circleId, testDb.getCircles(ownerB).first().circleId)

        // Panic wipe removes everything from disk & StateFlows
        CircleService.wipe(app)
        assertTrue(testDb.getCircles(ownerB).isEmpty())
        assertTrue(CircleService.circles.value.isEmpty())
        assertTrue(CircleService.invites.value.isEmpty())
        assertTrue(CircleService.messagesByCircle.value.isEmpty())
        assertEquals(0, CircleService.totalUnreadCount.value)
    }

    @Test
    fun futureRumorTimestampIsClampedToPreventMessageAndInvitePinning() {
        val alice = NostrIdentity.generate()
        val bob = NostrIdentity.generate()
        val carol = NostrIdentity.generate()
        val nowSec = 1_750_000_000

        val spoofedFutureRumor = NostrEvent(
            pubkey = bob.publicKeyHex.lowercase(),
            createdAt = Int.MAX_VALUE,
            kind = NostrKind.DIRECT_MESSAGE,
            tags = listOf(
                listOf("p", alice.publicKeyHex.lowercase()),
                listOf("p", carol.publicKeyHex.lowercase()),
                listOf("subject", "Future Pin Attempt")
            ),
            content = "Pinned forever?"
        )
        val parsed = CircleProtocol.parseIncomingRumor(
            geohash = "",
            rumor = spoofedFutureRumor,
            identityPubkeyHex = alice.publicKeyHex,
            activeAccountPubkeyHex = alice.publicKeyHex,
            fallbackNowSec = nowSec
        )
        assertNotNull(parsed)
        assertEquals(nowSec + CircleProtocol.MAX_FUTURE_SKEW_SECONDS, parsed!!.createdAt)
    }

    @Test
    fun photoCaptionBudgetPreventsPostUploadContentOverflow() {
        val maxFour = CircleProtocol.maxCaptionChars(4)
        assertTrue(maxFour in 1 until CircleProtocol.MAX_CONTENT_CHARS)
        val caption = "a".repeat(maxFour)
        val urls = (1..4).map { i ->
            "https://blossom.primal.net/${hexKey(80 + i)}.jpg"
        }
        val combined = CircleService.buildMessageContent(caption, urls)
        assertNotNull(combined)
        assertTrue(combined!!.length <= CircleProtocol.MAX_CONTENT_CHARS)

        // Full 2000-char caption plus an attached URL is rejected.
        val tooLong = CircleService.buildMessageContent(
            "b".repeat(CircleProtocol.MAX_CONTENT_CHARS),
            listOf(urls.first())
        )
        assertNull(tooLong)
    }

    @Test
    fun directVerifiedNearbyDeliverySendsOnlyToConnectedCircleMembers() {
        val alice = NostrIdentity.generate()
        val bob = NostrIdentity.generate()
        val carol = NostrIdentity.generate()

        val groupMsg = NostrProtocol.createGroupPrivateMessage(
            content = "Offline trail check-in",
            recipientPubkeys = listOf(bob.publicKeyHex, carol.publicKeyHex),
            senderIdentity = alice,
            subject = "Trail Crew"
        )

        val delivered = mutableListOf<Triple<String, ByteArray, Boolean>>()
        val sentCount = CircleService.deliverToVerifiedNearbyPeers(
            ownerPubkeyHex = alice.publicKeyHex,
            giftWraps = groupMsg.giftWraps,
            nearbyPeersProvider = {
                listOf(
                    GatewayService.VerifiedNearbyAccountPeer("peer-bob", bob.publicKeyHex),
                    // Self or unrelated nearby peer should never receive a Circle wrap.
                    GatewayService.VerifiedNearbyAccountPeer("peer-self", alice.publicKeyHex),
                    GatewayService.VerifiedNearbyAccountPeer("peer-stranger", hexKey(99))
                )
            },
            sendCarrier = { peerId, payload, allowFallback ->
                delivered += Triple(peerId, payload, allowFallback)
                true
            }
        )

        assertEquals(1, sentCount)
        assertEquals(1, delivered.size)
        val (peerId, rawCarrier, allowFallback) = delivered.single()
        assertEquals("peer-bob", peerId)
        assertFalse("Direct verified nearby delivery must not use mesh flood fallback", allowFallback)

        val carrier = NostrCarrierPacket.decode(rawCarrier)
        assertNotNull(carrier)
        assertEquals(NostrCarrierPacket.Direction.ACCOUNT_DOWNLINK_DM, carrier!!.direction)
        val wrapEvent = NostrEvent.fromJsonString(carrier.eventJson!!.toString(Charsets.UTF_8))
        assertNotNull(wrapEvent)
        val decrypted = NostrProtocol.decryptPrivateMessageRumor(wrapEvent!!, bob)
        assertNotNull(decrypted)
        assertEquals("Offline trail check-in", decrypted!!.content)
        assertEquals(alice.publicKeyHex.lowercase(), decrypted.pubkey.lowercase())
    }

    @Test
    fun acceptedRecentDmPubkeysExcludesUnacceptedStrangerRequests() {
        val me = hexKey(1)
        val followedPeer = hexKey(2)
        val acceptedPeer = hexKey(3)
        val writtenPeer = hexKey(4)
        val strangerPeer = hexKey(5)

        fun conv(pubkey: String, fromMe: Boolean, timeMs: Long) = MergedConversation(
            id = "acct:$pubkey",
            accountPubkey = pubkey,
            nickname = null,
            aliases = setOf("nostr_${pubkey.take(16)}"),
            messages = listOf(
                DmMessage(
                    id = "m-$pubkey",
                    timeMs = timeMs,
                    fromMe = fromMe,
                    text = "hi",
                    route = DmRoute.NOSTR
                )
            )
        )

        val conversations = listOf(
            conv(strangerPeer, fromMe = false, timeMs = 500L),
            conv(writtenPeer, fromMe = true, timeMs = 400L),
            conv(acceptedPeer, fromMe = false, timeMs = 300L),
            conv(followedPeer, fromMe = false, timeMs = 200L),
            conv(me, fromMe = true, timeMs = 100L)
        )

        val result = acceptedRecentDmPubkeys(
            conversations = conversations,
            follows = setOf(followedPeer),
            accepted = setOf("acct:$acceptedPeer"),
            ownPubkey = me
        )

        assertEquals(listOf(writtenPeer, acceptedPeer, followedPeer), result)
        assertFalse("Unaccepted stranger DM request must never appear in picker", strangerPeer in result)
        assertFalse("Own pubkey must be excluded", me in result)
    }

    @Test
    fun deleteInviteTombstonesDeclinedInviteAgainstReplay() {
        val alice = NostrIdentity.generate()
        val stranger = NostrIdentity.generate()
        val member3 = NostrIdentity.generate()
        val owner = alice.publicKeyHex.lowercase()
        activateAccount(alice)

        val now = 1_800_000_000
        val strangerRumor = NostrEvent(
            pubkey = stranger.publicKeyHex.lowercase(),
            createdAt = now,
            kind = NostrKind.DIRECT_MESSAGE,
            tags = listOf(
                listOf("p", owner),
                listOf("p", member3.publicKeyHex.lowercase()),
                listOf("subject", "Declined Group")
            ),
            content = "First ping"
        )
        assertTrue(
            CircleService.onIncomingRumor(
                context = app,
                geohash = "",
                rumor = strangerRumor,
                identityPubkeyHex = owner,
                activeAccountPubkeyHex = owner,
                isKnownSenderOverride = false
            )
        )
        val inviteId = CircleService.invites.value.single().circleId
        assertTrue(CircleService.deleteInvite(app, inviteId, owner))
        assertTrue(CircleService.invites.value.isEmpty())
        assertTrue(CircleService.circles.value.isEmpty())

        val replayed = strangerRumor.copy(createdAt = now + 30, content = "Replayed invite")
        assertTrue(
            CircleService.onIncomingRumor(
                context = app,
                geohash = "",
                rumor = replayed,
                identityPubkeyHex = owner,
                activeAccountPubkeyHex = owner,
                isKnownSenderOverride = false
            )
        )
        assertTrue("Deleted invite must stay tombstoned on replay", CircleService.invites.value.isEmpty())
        assertTrue(CircleService.circles.value.isEmpty())
        assertTrue(CircleService.messagesByCircle.value[inviteId].isNullOrEmpty())
    }
}
