package app.kyrn.circles

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import app.kyrn.feed.FeedAccount
import app.kyrn.feed.FeedDatabase
import app.kyrn.feed.FeedKeys
import app.kyrn.feed.FeedNetwork
import app.kyrn.feed.ProfileMetadata
import app.kyrn.gateway.GatewayService
import app.kyrn.nostr.OnlineDmHandler
import app.kyrn.nostr.NostrEvent
import app.kyrn.nostr.NostrIdentity
import app.kyrn.nostr.NostrKind
import app.kyrn.nostr.Nip17Cipher
import app.kyrn.nostr.PqKeys
import app.kyrn.nostr.PqPinLogic
import app.kyrn.nostr.PqPins
import app.kyrn.nostr.PqPrekey
import app.kyrn.nostr.PqWrap
import app.kyrn.nostr.WrapKey
import app.kyrn.nostr.eventSigner
import app.kyrn.services.ChatStateHub
import app.kyrn.services.ChatStore
import app.kyrn.services.InMemoryChatStoreCipher
import app.kyrn.services.SeenMessageLedger
import app.kyrn.shell.DmMessage
import app.kyrn.shell.DmRoute
import app.kyrn.shell.MergedConversation
import app.kyrn.shell.acceptedRecentDmPubkeys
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
@Config(sdk = [33], manifest = Config.NONE)
@OptIn(ExperimentalCoroutinesApi::class)
class CircleProtocolTest {
    private lateinit var app: Application
    private lateinit var scope: CoroutineScope
    private lateinit var testDbName: String
    private lateinit var testDb: CircleDatabase
    private lateinit var conversationDbName: String
    private lateinit var conversationRepository: ChatStore

    private fun hexKey(seed: Int): String = "%064x".format(seed)

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        app = RuntimeEnvironment.getApplication()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        ChatStateHub.clear()
        FeedNetwork.offlineForTests = true

        app.getSharedPreferences("feed_account", Context.MODE_PRIVATE).edit().clear().commit()
        FeedAccount.useInMemoryVaultsForTests(app)
        FeedAccount.resetForTests()

        testDbName = "circles-test-${UUID.randomUUID()}.db"
        testDb = CircleDatabase.createForTest(app, testDbName)
        CircleService.resetForTests()
        CircleService.databaseProviderForTests = { testDb }

        conversationDbName = "circles-dm-test-${UUID.randomUUID()}.db"
        conversationRepository = ChatStore(
            context = app,
            dispatcher = Dispatchers.Unconfined,
            databaseName = conversationDbName,
            cipher = InMemoryChatStoreCipher()
        )
        ChatStateHub.setChatStoreForTest(conversationRepository)
    }

    @After
    fun tearDown() {
        PqPins.wipe(app)
        CircleService.resetForTests()
        runCatching { testDb.close() }
        app.deleteDatabase(testDbName)

        ChatStateHub.clear()
        ChatStateHub.setChatStoreForTest(null)
        conversationRepository.closeForTest()
        app.deleteDatabase(conversationDbName)

        FeedAccount.resetForTests()
        FeedAccount.accountVaultProvider = null
        FeedAccount.walletVaultProvider = null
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
        val group = Nip17Cipher.createGroupPrivateMessage(
            content = "Meet at the ridge at 6pm",
            recipientPubkeys = listOf(bob.publicKeyHex, carol.publicKeyHex),
            senderSigner = alice.eventSigner(),
            subject = "Trail Crew",
            replyToId = null,
            createdAtSec = createdAt,
            wrapKeys = { WrapKey.Classic }
        )

        assertEquals(3, group.giftWraps.size)
        val expectedCircleId = CircleProtocol.computeCircleId(
            listOf(alice.publicKeyHex, bob.publicKeyHex, carol.publicKeyHex)
        )
        assertNotNull(expectedCircleId)

        val byTarget = group.giftWraps.toMap()
        assertTrue(byTarget.containsKey(alice.publicKeyHex.lowercase()))
        assertTrue(byTarget.containsKey(bob.publicKeyHex.lowercase()))
        assertTrue(byTarget.containsKey(carol.publicKeyHex.lowercase()))

        for (member in listOf(alice, bob, carol)) {
            val wrap = byTarget[member.publicKeyHex.lowercase()]!!
            assertEquals(NostrKind.GIFT_WRAP, wrap.kind)
            val decrypted = Nip17Cipher.decryptPrivateMessageRumor(wrap, member.eventSigner())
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

        val bobWrap = byTarget[bob.publicKeyHex.lowercase()]!!
        assertNull(Nip17Cipher.decryptPrivateMessageRumor(bobWrap, outsider.eventSigner()))
    }

    @Test
    fun threadedRepliesPreserveParentEventTagAndRejectSelfReplyLoop() {
        val alice = NostrIdentity.generate()
        val bob = NostrIdentity.generate()
        val carol = NostrIdentity.generate()

        val root = Nip17Cipher.createGroupPrivateMessage(
            content = "Bring rain gear",
            recipientPubkeys = listOf(bob.publicKeyHex, carol.publicKeyHex),
            senderSigner = alice.eventSigner(),
            subject = "Trail Crew",
            wrapKeys = { WrapKey.Classic }
        )
        val reply = Nip17Cipher.createGroupPrivateMessage(
            content = "Got extra ponchos!",
            recipientPubkeys = listOf(alice.publicKeyHex, carol.publicKeyHex),
            senderSigner = bob.eventSigner(),
            subject = "Trail Crew",
            replyToId = root.rumor.id,
            wrapKeys = { WrapKey.Classic }
        )

        val aliceWrap = reply.giftWraps.first { it.first == alice.publicKeyHex.lowercase() }.second
        val decrypted = Nip17Cipher.decryptPrivateMessageRumor(aliceWrap, alice.eventSigner())!!
        val parsed = CircleProtocol.parseIncomingRumor(
            geohash = "",
            rumor = decrypted,
            identityPubkeyHex = alice.publicKeyHex,
            activeAccountPubkeyHex = alice.publicKeyHex
        )
        assertNotNull(parsed)
        assertEquals(root.rumor.id, parsed!!.replyToId)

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

        assertNull(CircleService.createCircle(app, "", listOf(bob.publicKeyHex, carol.publicKeyHex), owner))
        assertNull(CircleService.createCircle(app, "   \n\t ", listOf(bob.publicKeyHex, carol.publicKeyHex), owner))
        assertNull(CircleService.createCircle(app, "Duo", listOf(bob.publicKeyHex), owner))

        val created = CircleService.createCircle(app, "Family", listOf(bob.publicKeyHex, carol.publicKeyHex), owner)
        assertNotNull(created)
        assertEquals("Family", created!!.name)
        assertEquals(3, created.members.size)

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

        assertTrue(CircleProtocol.isEligibleCircleRumor("", validGroupRumor, alice, alice))

        assertFalse(CircleProtocol.isEligibleCircleRumor("u4pruydqqvj", validGroupRumor, alice, alice))

        assertFalse(
            CircleProtocol.isEligibleCircleRumor("", validGroupRumor.copy(kind = NostrKind.TEXT_NOTE), alice, alice)
        )

        val paymentRumor = validGroupRumor.copy(
            tags = validGroupRumor.tags + listOf(listOf("kaspa_txid", hexKey(55)))
        )
        assertFalse(CircleProtocol.isEligibleCircleRumor("", paymentRumor, alice, alice))

        assertFalse(CircleProtocol.isEligibleCircleRumor("", validGroupRumor, dave, dave))

        assertFalse(CircleProtocol.isEligibleCircleRumor("", validGroupRumor, alice, dave))

        val oneOnOne = validGroupRumor.copy(tags = listOf(listOf("p", alice)))
        assertFalse(CircleProtocol.isEligibleCircleRumor("", oneOnOne, alice, alice))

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

        assertTrue(CircleService.setMuted(app, friendCircleId, true, owner))
        assertEquals(0, CircleService.totalUnreadCount.value)
        assertTrue(CircleService.setMuted(app, friendCircleId, false, owner))
        assertEquals(1, CircleService.totalUnreadCount.value)

        assertTrue(CircleService.renameCircle(app, friendCircleId, "Friday Crew", owner))
        assertEquals("Friday Crew", CircleService.circles.value.first().name)
        CircleService.markRead(app, friendCircleId, owner)
        assertEquals(0, CircleService.totalUnreadCount.value)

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

        ChatStateHub.setNickname("alice")
        val seenStore = mock<SeenMessageLedger>()
        whenever(seenStore.hasDelivered(any())).thenReturn(true)
        whenever(seenStore.hasBeenReadLocally(any())).thenReturn(false)

        val handler = OnlineDmHandler(
            application = app,
            scope = scope,
            seenStoreProvider = { seenStore }
        )

        val groupMsg = Nip17Cipher.createGroupPrivateMessage(
            content = "Secret family update",
            recipientPubkeys = listOf(alice.publicKeyHex, carol.publicKeyHex),
            senderSigner = bob.eventSigner(),
            subject = "Family",
            wrapKeys = { WrapKey.Classic }
        )
        val aliceWrap = groupMsg.giftWraps.first { it.first == alice.publicKeyHex.lowercase() }.second
        handler.onGiftWrap(aliceWrap, alice)

        assertEquals(1, CircleService.invites.value.size)
        val circleId = CircleService.invites.value.first().circleId
        val msgs = CircleService.messagesByCircle.value[circleId].orEmpty()
        assertEquals(1, msgs.size)
        assertEquals("Secret family update", msgs.first().content)
        assertTrue(ChatStateHub.privateMessages.value.isEmpty())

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

        val dmWrap = Nip17Cipher.createPrivateMessage("Normal DM", alice.publicKeyHex, bob.eventSigner(), wrapKeys = { WrapKey.Classic }).first()
        handler.onGiftWrap(dmWrap, alice)

        assertEquals(1, CircleService.circles.value.size)
        assertEquals(0, CircleService.invites.value.size)
        assertTrue(ChatStateHub.privateMessages.value.values.flatten().any { it.content == "Normal DM" })
    }

    @Test
    fun strictOwnerScopingCapsAndPanicWipe() = runBlocking {
        val ownerA = hexKey(101)
        val ownerB = hexKey(102)
        val m1 = hexKey(201)
        val m2 = hexKey(202)
        val now = (System.currentTimeMillis() / 1000L).toInt()

        assertNull(CircleService.createCircle(app, "Bad", listOf(m1, m2), ownerPubkeyOverride = ""))
        assertTrue(testDb.getCircles("").isEmpty())
        assertTrue(testDb.getCircles("not-hex").isEmpty())

        val circleA = CircleService.createCircle(app, "OwnerA Group", listOf(m1, m2), ownerPubkeyOverride = ownerA)!!
        assertEquals(1, testDb.getCircles(ownerA).size)
        assertTrue(testDb.getCircles(ownerB).isEmpty())

        val circleB = CircleService.createCircle(app, "OwnerB Group", listOf(m1, m2), ownerPubkeyOverride = ownerB)!!
        assertEquals(1, testDb.getCircles(ownerB).size)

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

        CircleService.clearOtherOwners(app, ownerB)
        assertTrue(testDb.getCircles(ownerA).isEmpty())
        assertTrue(testDb.getMessages(ownerA, circleA.circleId).isEmpty())
        assertEquals(1, testDb.getCircles(ownerB).size)
        assertEquals(circleB.circleId, testDb.getCircles(ownerB).first().circleId)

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

        val groupMsg = Nip17Cipher.createGroupPrivateMessage(
            content = "Offline trail check-in",
            recipientPubkeys = listOf(bob.publicKeyHex, carol.publicKeyHex),
            senderSigner = alice.eventSigner(),
            subject = "Trail Crew",
            wrapKeys = { WrapKey.Classic }
        )

        val delivered = mutableListOf<Pair<String, String>>()
        val sentCount = CircleService.deliverToVerifiedNearbyPeers(
            ownerPubkeyHex = alice.publicKeyHex,
            giftWraps = groupMsg.giftWraps,
            nearbyPeersProvider = {
                listOf(
                    GatewayService.VerifiedNearbyAccountPeer("peer-bob", bob.publicKeyHex),
                    GatewayService.VerifiedNearbyAccountPeer("peer-self", alice.publicKeyHex),
                    GatewayService.VerifiedNearbyAccountPeer("peer-stranger", hexKey(99))
                )
            },
            enqueueWrap = { peerPub, wrap ->
                delivered += peerPub to wrap.toJsonString()
                true
            }
        )

        assertEquals(1, sentCount)
        assertEquals(1, delivered.size)
        val (peerPub, rawJson) = delivered.single()
        assertEquals(bob.publicKeyHex.lowercase(), peerPub.lowercase())
        val wrapEvent = NostrEvent.fromJsonString(rawJson)
        assertNotNull(wrapEvent)
        val decrypted = Nip17Cipher.decryptPrivateMessageRumor(wrapEvent!!, bob.eventSigner())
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

    @Test
    fun circlePostIsNotSentWhenOneMemberKeyIsUnusable() {
        val alice = NostrIdentity.generate()
        activateAccount(alice)
        val owner = alice.publicKeyHex.lowercase()
        val m1 = NostrIdentity.generate().publicKeyHex.lowercase()
        val m2 = NostrIdentity.generate().publicKeyHex.lowercase()
        val m3 = NostrIdentity.generate().publicKeyHex.lowercase()
        val circle = CircleService.createCircle(app, "Trio", listOf(m1, m2, m3), owner)!!

        val dispatched = mutableListOf<Pair<String, NostrEvent>>()
        CircleService.identityProviderForTests = { alice }
        CircleService.giftWrapDispatcherForTests = { _, target, ev -> dispatched.add(target to ev) }

        val sk = PqKeys.privateKeyFromSeed64(ByteArray(64) { (it * 3 + 1).toByte() })
        val ek = PqKeys.parsePublicKey(sk.publicKey)!!.encoded
        val decision = PqPins.apply(app, owner, m2, PqPrekey.Result.Accepted(ek, 100L, "1".repeat(64)))
        assertTrue(decision is PqPinLogic.Decision.First)

        assertNotNull(CircleService.sendPost(app, circle.circleId, "before"))
        assertEquals(4, dispatched.size)
        assertEquals(listOf(m2), dispatched.filter { it.second.content.startsWith(PqWrap.PREFIX) }.map { it.first })
        dispatched.clear()

        PqPins.closeForTests()
        SQLiteDatabase.openDatabase(app.getDatabasePath(PqPins.DB_NAME).path, null, SQLiteDatabase.OPEN_READWRITE).use {
            it.execSQL("UPDATE pq_pins SET mlkem_pk_sha256 = ?", arrayOf("0".repeat(64)))
        }
        assertNull(CircleService.sendPost(app, circle.circleId, "after"))
        assertTrue(dispatched.isEmpty())
        assertFalse(CircleService.messagesByCircle.value[circle.circleId].orEmpty().any { it.content == "after" })
    }

    @Test
    fun offlineTargetedCircleDeliveryQueuesAllMembersBeforeBleHandshake() {
        val alice = NostrIdentity.generate()
        val bob = NostrIdentity.generate()
        val carol = NostrIdentity.generate()

        val groupMsg = Nip17Cipher.createGroupPrivateMessage(
            content = "Cold-start offline Circle note",
            recipientPubkeys = listOf(bob.publicKeyHex, carol.publicKeyHex),
            senderSigner = alice.eventSigner(),
            subject = "Camp Crew",
            wrapKeys = { WrapKey.Classic }
        )

        val delivered = mutableListOf<String>()
        val sentCount = CircleService.deliverToVerifiedNearbyPeers(
            ownerPubkeyHex = alice.publicKeyHex,
            giftWraps = groupMsg.giftWraps,
            nearbyPeersProvider = { emptyList() },
            requireNearbyMatch = false,
            enqueueWrap = { peerPub, _ ->
                delivered += peerPub.lowercase()
                true
            }
        )

        assertEquals(2, sentCount)
        assertEquals(
            setOf(bob.publicKeyHex.lowercase(), carol.publicKeyHex.lowercase()),
            delivered.toSet()
        )
        assertFalse(alice.publicKeyHex.lowercase() in delivered)
    }

    @Test
    fun enqueueGiftWrapForPeerDerivesDeterministicTargetPeerIdWhenNotYetConnected() {
        val alice = NostrIdentity.generate()
        val bob = NostrIdentity.generate()
        val wraps = Nip17Cipher.createPrivateMessage(
            content = "Cold-start offline DM",
            recipientPubkey = bob.publicKeyHex,
            senderSigner = alice.eventSigner(),
            wrapKeys = { WrapKey.Classic }
        )
        val bobWrap = wraps.first { ev ->
            ev.tags.any { it.size >= 2 && it[0] == "p" && it[1].equals(bob.publicKeyHex, ignoreCase = true) }
        }

        val captured = mutableListOf<app.kyrn.link.sync.StoredEnvelope>()
        val gw = GatewayService(clockMs = { 1_700_000_000_000L })
        gw.verifiedNearbyAccountPeers = { emptyList() }
        gw.enqueueEnvelope = { env ->
            captured += env
            true
        }

        assertFalse(gw.enqueueGiftWrapForPeer(bob.publicKeyHex, bobWrap, requireNearbyMatch = true))
        assertTrue(captured.isEmpty())

        assertTrue(gw.enqueueGiftWrapForPeer(bob.publicKeyHex, bobWrap, requireNearbyMatch = false))
        assertEquals(1, captured.size)
        assertEquals(bob.publicKeyHex.lowercase().take(16), captured.single().targetPeerId)
    }
}
