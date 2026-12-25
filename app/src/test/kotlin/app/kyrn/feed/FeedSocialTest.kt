package app.kyrn.feed

import android.content.Context
import app.kyrn.nostr.NostrKeyCrypto
import app.kyrn.nostr.NostrEvent
import app.kyrn.nostr.NostrKind
import app.kyrn.nostr.RelayPool
import app.kyrn.shell.Overlay
import app.kyrn.shell.ShellNavigator
import app.kyrn.shell.Tab
import kotlinx.coroutines.runBlocking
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
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import app.kyrn.kaspa.core.KaspaWalletKey
import app.kyrn.nostr.NostrIdentity
import app.kyrn.nostr.NostrIdentityBridge
import app.kyrn.shell.WalletHostLogic
import app.kyrn.shell.WelcomeStep

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class FeedSocialTest {
    private lateinit var context: Context
    private lateinit var db: FeedDatabase

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        FeedNetwork.offlineForTests = true
        FeedAccount.useInMemoryVaultsForTests(context)
        FeedAccount.resetForTests()
        db = FeedDatabase.getInstance(context)
        db.wipeAll()
        ShellNavigator.reset()
    }

    @After
    fun tearDown() = runBlocking {
        FeedAccount.wipe(context)
        FeedAccount.resetForTests()
        FeedAccount.accountVaultProvider = null
        FeedAccount.walletVaultProvider = null
        FeedNetwork.offlineForTests = false
        db.wipeAll()
        ShellNavigator.reset()
    }

    private fun dummyTextNoteEvent(
        id: String,
        pubkey: String,
        createdAt: Int,
        text: String
    ): NostrEvent {
        val escapedText = text.replace("\\", "\\\\").replace("\"", "\\\"")
        val json = """{"id":"$id","pubkey":"$pubkey","created_at":$createdAt,"kind":1,"tags":[],"content":"$escapedText","sig":"${"00".repeat(64)}"}"""
        return requireNotNull(NostrEvent.fromJsonString(json))
    }

    @Test
    fun nostrEventSocialFactoriesSignAndParseNip10Tags() {
        val (priv, pub) = NostrKeyCrypto.generateKeyPair()
        val (_, targetAuthor) = NostrKeyCrypto.generateKeyPair()
        val rootId = "a".repeat(64)
        val parentReplyId = "b".repeat(64)

        val directReply = NostrEvent.createReply(
            content = "First reply!",
            rootId = rootId,
            replyToId = rootId,
            replyToPubkey = targetAuthor,
            publicKeyHex = pub,
            privateKeyHex = priv,
            createdAt = 1_700_000_100
        )
        assertEquals(NostrKind.TEXT_NOTE, directReply.kind)
        assertTrue(directReply.isValidSignature())
        val (dReplyTo, dRoot, dPub) = FeedNetwork.parseTags(directReply)
        assertEquals(rootId, dReplyTo)
        assertEquals(rootId, dRoot)
        assertEquals(targetAuthor, dPub)

        val nestedReply = NostrEvent.createReply(
            content = "Nested reply!",
            rootId = rootId,
            replyToId = parentReplyId,
            replyToPubkey = targetAuthor,
            publicKeyHex = pub,
            privateKeyHex = priv,
            createdAt = 1_700_000_200
        )
        assertTrue(nestedReply.isValidSignature())
        val (nReplyTo, nRoot, nPub) = FeedNetwork.parseTags(nestedReply)
        assertEquals(parentReplyId, nReplyTo)
        assertEquals(rootId, nRoot)
        assertEquals(targetAuthor, nPub)

        val reaction = NostrEvent.createReaction(
            targetEventId = rootId,
            targetPubkey = targetAuthor,
            emoji = "+",
            publicKeyHex = pub,
            privateKeyHex = priv,
            createdAt = 1_700_000_300
        )
        assertEquals(NostrKind.REACTION, reaction.kind)
        assertEquals("+", reaction.content)
        assertTrue(reaction.isValidSignature())
        assertTrue(reaction.tags.any { it.size >= 2 && it[0] == "e" && it[1] == rootId })
        assertTrue(reaction.tags.any { it.size >= 2 && it[0] == "p" && it[1] == targetAuthor })

        val repost = NostrEvent.createRepost(
            targetId = rootId,
            targetPubkey = targetAuthor,
            rawEventJson = """{"id":"$rootId"}""",
            publicKeyHex = pub,
            privateKeyHex = priv,
            createdAt = 1_700_000_400
        )
        assertEquals(NostrKind.REPOST, repost.kind)
        assertTrue(repost.isValidSignature())
        assertTrue(repost.tags.any { it.size >= 2 && it[0] == "e" && it[1] == rootId })

        val contactList = NostrEvent.createContactList(
            followedPubkeys = listOf(targetAuthor.uppercase(), targetAuthor),
            publicKeyHex = pub,
            privateKeyHex = priv,
            createdAt = 1_700_000_500
        )
        assertEquals(NostrKind.CONTACTS, contactList.kind)
        assertTrue(contactList.isValidSignature())
        val pTags = contactList.tags.filter { it.size >= 2 && it[0] == "p" }.map { it[1] }
        assertEquals(listOf(targetAuthor), pTags)

        val tipReceipt = NostrEvent.createKaspaTipReceipt(
            targetEventId = rootId,
            recipientPubkey = targetAuthor,
            address = "kaspa:qqtestaddress0000000000000000000000000000000000000000000000",
            amountSompi = 500_000_000L,
            txId = "tx123",
            note = "Great post",
            publicKeyHex = pub,
            privateKeyHex = priv,
            createdAt = 1_700_000_600
        )
        assertEquals(NostrKind.KASPA_TIP_RECEIPT, tipReceipt.kind)
        assertTrue(tipReceipt.isValidSignature())
        assertTrue(tipReceipt.tags.any { it.size >= 2 && it[0] == "e" && it[1] == rootId })
        assertTrue(tipReceipt.tags.any { it.size >= 2 && it[0] == "p" && it[1] == targetAuthor })
        assertTrue(tipReceipt.tags.any { it.size >= 2 && it[0] == "kaspa_addr" && it[1] == "kaspa:qqtestaddress0000000000000000000000000000000000000000000000" })
        assertTrue(tipReceipt.tags.any { it.size >= 2 && it[0] == "amount_sompi" && it[1] == "500000000" })
        assertTrue(tipReceipt.tags.any { it.size >= 2 && it[0] == "txid" && it[1] == "tx123" })
    }

    @Test
    fun feedDatabaseFollowsThreadsSearchStatsAndAlerts() {
        val alice = "1".repeat(64)
        val bob = "2".repeat(64)
        val carol = "3".repeat(64)

        db.addFollow(alice.uppercase())
        assertTrue(db.isFollowing(alice))
        assertEquals(setOf(alice), db.getFollows())
        db.addFollow(bob)
        db.removeFollow(alice)
        assertFalse(db.isFollowing(alice))
        assertEquals(setOf(bob), db.getFollows())
        db.setFollows(listOf(alice, carol.uppercase()))
        assertEquals(setOf(alice, carol), db.getFollows())

        val rootId = "a".repeat(64)
        val rootPost = FeedPost(
            id = rootId,
            pubkey = alice,
            createdAt = 100,
            text = "A top-level note: 50% off Kaspa fees!"
        )
        val otherRootId = "b".repeat(64)
        val otherPost = FeedPost(
            id = otherRootId,
            pubkey = carol,
            createdAt = 105,
            text = "50 dollars in Kaspa today"
        )
        val reply1Id = "c".repeat(64)
        val reply1 = FeedPost(
            id = reply1Id,
            pubkey = bob,
            createdAt = 110,
            text = "Replying directly to Alice",
            replyToId = rootId,
            rootId = rootId,
            replyToPubkey = alice
        )
        val reply2Id = "d".repeat(64)
        val reply2 = FeedPost(
            id = reply2Id,
            pubkey = carol,
            createdAt = 120,
            text = "Nested reply in thread",
            replyToId = reply1Id,
            rootId = rootId,
            replyToPubkey = bob
        )

        db.putPost(rootPost, dummyTextNoteEvent(rootId, alice, 100, rootPost.text))
        db.putPost(otherPost, dummyTextNoteEvent(otherRootId, carol, 105, otherPost.text))
        db.putPost(reply1, dummyTextNoteEvent(reply1Id, bob, 110, reply1.text))
        db.putPost(reply2, dummyTextNoteEvent(reply2Id, carol, 120, reply2.text))

        val cachedTop = db.getCachedPosts()
        assertEquals(listOf(otherRootId, rootId), cachedTop.map { it.id })

        assertNotNull(db.getPost(reply2Id))

        val threadReplies = db.getRepliesForThread(rootId)
        assertEquals(listOf(reply1Id, reply2Id), threadReplies.map { it.id })

        assertEquals(listOf(otherRootId), db.getPostsByAuthor(carol).filter { it.replyToId == null }.map { it.id })
        assertEquals(listOf(reply2Id, otherRootId), db.getPostsByAuthor(carol).map { it.id })

        val pctMatches = db.searchPosts("50%")
        assertEquals(listOf(rootId), pctMatches.map { it.id })

        db.recordInteraction("ev_like_1", rootId, bob, NostrKind.REACTION, "+", 200)
        db.recordInteraction("ev_like_2", rootId, bob, NostrKind.REACTION, "+", 201)
        db.recordInteraction("ev_like_3", rootId, carol, NostrKind.REACTION, "+", 202)
        db.recordInteraction("ev_repost_1", rootId, bob, NostrKind.REPOST, "", 203)
        db.recordInteraction("ev_tip_1", rootId, bob, NostrKind.KASPA_TIP_RECEIPT, "1 KAS", 204)
        db.recordInteraction("ev_tip_2", rootId, bob, NostrKind.KASPA_TIP_RECEIPT, "2 KAS", 205)

        val statsForBob = db.getPostStats(listOf(rootId, otherRootId), bob.uppercase())
        val rootStats = statsForBob.getValue(rootId)
        assertEquals(2, rootStats.replyCount)
        assertEquals(2, rootStats.likeCount)
        assertEquals(1, rootStats.repostCount)
        assertEquals(2, rootStats.tipCount)
        assertTrue(rootStats.likedByMe)
        assertTrue(rootStats.repostedByMe)

        val statsForCarol = db.getPostStats(listOf(rootId), carol)
        assertTrue(statsForCarol.getValue(rootId).likedByMe)
        assertFalse(statsForCarol.getValue(rootId).repostedByMe)

        db.putAlert(FeedDatabase.FeedAlert("al1", bob, NostrKind.REACTION, rootId, "Liked your post", 300))
        db.putAlert(FeedDatabase.FeedAlert("al2", carol, NostrKind.KASPA_TIP_RECEIPT, rootId, "Tipped 5 KAS", 400))
        val alerts = db.getAlerts()
        assertEquals(listOf("al2", "al1"), alerts.map { it.id })

        db.wipeAll()
        assertTrue(db.getFollows().isEmpty())
        assertTrue(db.getCachedPosts().isEmpty())
        assertTrue(db.getAlerts().isEmpty())
        assertNull(db.getPost(rootId))
    }

    @Test
    fun shellNavigatorThreadAndComposeBackStack() {
        ShellNavigator.select(Tab.HOME)
        ShellNavigator.openThread("post_abc")
        assertEquals(Overlay.THREAD, ShellNavigator.overlay)
        assertEquals("post_abc", ShellNavigator.threadPostId)

        ShellNavigator.openCompose(replyToId = "post_abc")
        assertEquals(Overlay.COMPOSE_POST, ShellNavigator.overlay)
        assertEquals("post_abc", ShellNavigator.replyToPostId)
        assertEquals("post_abc", ShellNavigator.threadPostId)

        ShellNavigator.closeOverlay()
        assertEquals(Overlay.THREAD, ShellNavigator.overlay)
        assertEquals("post_abc", ShellNavigator.threadPostId)
        assertNull(ShellNavigator.replyToPostId)

        ShellNavigator.closeOverlay()
        assertNull(ShellNavigator.overlay)
        assertNull(ShellNavigator.threadPostId)
    }

    @Test
    fun importedAccountFollowListProtectedUntilSynced() {
        val (priv, pub) = NostrKeyCrypto.generateKeyPair()
        val (_, targetPub) = NostrKeyCrypto.generateKeyPair()
        val parsed = FeedKeys.parsePrivateKey(priv) as FeedKeys.ParseResult.Ok

        assertTrue(FeedAccount.importKey(context, parsed))
        assertFalse(FeedAccount.isFollowsSynced(context))
        assertTrue(db.getFollows().isEmpty())
        assertTrue(FeedNetwork.follows.value.isEmpty())

        FeedNetwork.toggleFollow(context, targetPub)
        Thread.sleep(100)
        assertTrue(db.getFollows().isEmpty())
        assertTrue(db.getPendingPublishes(pub).none { it.event.kind == NostrKind.CONTACTS })

        FeedAccount.markFollowsSynced(context, true)
        FeedNetwork.toggleFollow(context, targetPub)
        assertEquals(setOf(targetPub), db.getFollows())
        val queuedContacts = db.getPendingPublishes(pub).filter { it.event.kind == NostrKind.CONTACTS }
        assertEquals(1, queuedContacts.size)
        assertTrue(queuedContacts.first().event.isValidSignature())
        assertNotNull(FeedAccount.ownContactsEventJson(context))
    }

    @Test
    fun contactListPreservesRelayHintsPetnamesNonPTagsAndContent() {
        val (priv, pub) = NostrKeyCrypto.generateKeyPair()
        val (_, alice) = NostrKeyCrypto.generateKeyPair()
        val (_, bob) = NostrKeyCrypto.generateKeyPair()
        val (_, carol) = NostrKeyCrypto.generateKeyPair()

        val baseEvent = NostrEvent(
            pubkey = pub,
            createdAt = 1_700_000_500,
            kind = NostrKind.CONTACTS,
            tags = listOf(
                listOf("t", "kaspa"),
                listOf("p", alice.uppercase(), "wss://relay.one", "Alice"),
                listOf("p", bob, "wss://relay.two")
            ),
            content = """{"wss://relay.one":{"read":true,"write":true}}"""
        ).sign(priv)

        val updated = NostrEvent.createContactList(
            followedPubkeys = listOf(alice, carol),
            publicKeyHex = pub,
            privateKeyHex = priv,
            createdAt = 1_700_000_400,
            baseEvent = baseEvent
        )

        assertTrue(updated.isValidSignature())
        assertEquals(1_700_000_501, updated.createdAt)
        assertEquals(baseEvent.content, updated.content)
        assertTrue(updated.tags.contains(listOf("t", "kaspa")))
        assertTrue(updated.tags.contains(listOf("p", alice, "wss://relay.one", "Alice")))
        assertTrue(updated.tags.contains(listOf("p", carol)))
        assertFalse(updated.tags.any { it.size >= 2 && it[0] == "p" && it[1] == bob })
    }

    @Test
    fun putPostPreservesSignedEventAndRepostEmbedsJson() {
        val (authorPriv, authorPub) = NostrKeyCrypto.generateKeyPair()
        val (viewerPriv, viewerPub) = NostrKeyCrypto.generateKeyPair()
        val viewerParsed = FeedKeys.parsePrivateKey(viewerPriv) as FeedKeys.ParseResult.Ok
        assertTrue(FeedAccount.importKey(context, viewerParsed))
        FeedAccount.markFollowsSynced(context, true)

        val signedNote = NostrEvent.createTextNote(
            content = "Signed Nostr post with tags",
            publicKeyHex = authorPub,
            privateKeyHex = authorPriv,
            tags = listOf(listOf("t", "nostr")),
            createdAt = 1_700_001_000
        )
        val post = FeedPost(signedNote.id, authorPub, signedNote.createdAt, signedNote.content)
        db.putPost(post, signedNote)
        assertEquals(signedNote.sig, db.getPostEvent(post.id)?.sig)

        val unsignedStandIn = NostrEvent(
            id = post.id,
            pubkey = authorPub,
            createdAt = post.createdAt,
            kind = NostrKind.TEXT_NOTE,
            tags = emptyList(),
            content = post.text,
            sig = null
        )
        db.putPost(post, unsignedStandIn)
        val preserved = db.getPostEvent(post.id)
        assertNotNull(preserved)
        assertEquals(signedNote.sig, preserved?.sig)
        assertTrue(preserved?.tags?.contains(listOf("t", "nostr")) == true)

        assertTrue(FeedNetwork.repost(context, post))
        val queuedRepost = db.getPendingPublishes(viewerPub).firstOrNull { it.event.kind == NostrKind.REPOST }
        assertNotNull(queuedRepost)
        assertEquals(db.getPostEventJson(post.id), queuedRepost?.event?.content)
        assertTrue(queuedRepost?.event?.isValidSignature() == true)
    }

    @Test
    fun toggleLikeAndRepostUndoWithNip09Deletion() {
        val (authorPriv, authorPub) = NostrKeyCrypto.generateKeyPair()
        val (viewerPriv, viewerPub) = NostrKeyCrypto.generateKeyPair()
        assertTrue(FeedAccount.importKey(context, FeedKeys.parsePrivateKey(viewerPriv) as FeedKeys.ParseResult.Ok))

        val signedNote = NostrEvent.createTextNote("Likeable & repostable", authorPub, authorPriv, emptyList(), 1_700_002_000)
        val post = FeedPost(signedNote.id, authorPub, signedNote.createdAt, signedNote.content)
        db.putPost(post, signedNote)

        assertTrue(FeedNetwork.toggleLike(context, post))
        assertEquals(1, FeedNetwork.stats.value[post.id]?.likeCount)
        assertTrue(FeedNetwork.stats.value[post.id]?.likedByMe == true)

        assertFalse(FeedNetwork.toggleLike(context, post))
        assertEquals(0, FeedNetwork.stats.value[post.id]?.likeCount)
        assertFalse(FeedNetwork.stats.value[post.id]?.likedByMe == true)
        val likeDel = db.getPendingPublishes(viewerPub).firstOrNull {
            it.event.kind == NostrKind.DELETION && it.event.tags.contains(listOf("k", NostrKind.REACTION.toString()))
        }
        assertNotNull(likeDel)
        assertTrue(likeDel!!.event.isValidSignature())

        assertTrue(FeedNetwork.repost(context, post))
        assertEquals(1, FeedNetwork.stats.value[post.id]?.repostCount)
        assertFalse(FeedNetwork.repost(context, post))
        assertEquals(0, FeedNetwork.stats.value[post.id]?.repostCount)
        assertFalse(FeedNetwork.stats.value[post.id]?.repostedByMe == true)
        val repostDel = db.getPendingPublishes(viewerPub).firstOrNull {
            it.event.kind == NostrKind.DELETION && it.event.tags.contains(listOf("k", NostrKind.REPOST.toString()))
        }
        assertNotNull(repostDel)
        assertTrue(repostDel!!.event.isValidSignature())
    }

    @Test
    fun recordTipSentRequiresValidTxId() {
        val (priv, pub) = NostrKeyCrypto.generateKeyPair()
        val (_, recipient) = NostrKeyCrypto.generateKeyPair()
        assertTrue(FeedAccount.importKey(context, FeedKeys.parsePrivateKey(priv) as FeedKeys.ParseResult.Ok))
        val postId = "f".repeat(64)
        val addr = "kaspa:qqtestaddress0000000000000000000000000000000000000000000000"

        assertFalse(FeedNetwork.recordTipSent(context, postId, recipient, addr, 100_000_000L, txId = null))
        assertFalse(FeedNetwork.recordTipSent(context, postId, recipient, addr, 100_000_000L, txId = "not-a-txid"))
        assertEquals(0, db.getPostStats(listOf(postId), pub).getValue(postId).tipCount)
        assertTrue(db.getPendingPublishes(pub).none { it.event.kind == NostrKind.KASPA_TIP_RECEIPT })

        val validTxId = "a".repeat(64)
        assertTrue(FeedNetwork.recordTipSent(context, postId, recipient, addr, 100_000_000L, txId = validTxId))
        assertEquals(1, db.getPostStats(listOf(postId), pub).getValue(postId).tipCount)
        val queuedTip = db.getPendingPublishes(pub).firstOrNull { it.event.kind == NostrKind.KASPA_TIP_RECEIPT }
        assertNotNull(queuedTip)
        assertTrue(queuedTip!!.event.tags.contains(listOf("txid", validTxId)))
    }

    @Test
    fun walletKeyIsSeparateFromNsecPreservedAcrossImportAndWiped() = runBlocking {
        FeedAccount.resetForTests()
        FeedAccount.ensureInit(context)
        assertFalse(FeedAccount.state.value.hasAccount)
        assertTrue(FeedAccount.createNew(context))

        val initialNsec = FeedAccount.privateKeyHex(context)
        val initialWalletSeed = FeedAccount.walletSeedHex(context)
        val initialKaspaKey = FeedAccount.useKaspaWallet(context) { w ->
            w.privateKey.joinToString("") { "%02x".format(it) }
        }
        assertNotNull(initialNsec)
        assertNotNull(initialWalletSeed)
        assertNotNull(initialKaspaKey)
        assertNotEquals(initialNsec, initialWalletSeed)
        assertNotEquals(
            KaspaWalletKey.fromWalletSeedHex(initialNsec!!)!!
                .privateKey.joinToString("") { "%02x".format(it) },
            initialKaspaKey
        )

        val (importedPriv, _) = NostrKeyCrypto.generateKeyPair()
        val parsed = FeedKeys.parsePrivateKey(importedPriv) as FeedKeys.ParseResult.Ok
        assertTrue(FeedAccount.importKey(context, parsed))
        assertEquals(importedPriv, FeedAccount.privateKeyHex(context))
        assertEquals(initialWalletSeed, FeedAccount.walletSeedHex(context))
        assertEquals(
            initialKaspaKey,
            FeedAccount.useKaspaWallet(context) { w -> w.privateKey.joinToString("") { "%02x".format(it) } }
        )
        assertNotEquals(
            KaspaWalletKey.fromWalletSeedHex(importedPriv)!!
                .privateKey.joinToString("") { "%02x".format(it) },
            initialKaspaKey
        )

        assertTrue(FeedAccount.wipe(context))
        assertNull(FeedAccount.privateKeyHex(context))
        assertNull(FeedAccount.walletSeedHex(context))
        assertNull(FeedAccount.useKaspaWallet(context) { it.address })
    }

    @Test
    fun encryptedBackupSaveRestoreWrongPasswordAndTamper() = runBlocking {
        val (origPriv, origPub) = NostrKeyCrypto.generateKeyPair()
        val origSeed = AccountBinding.generateWalletSeedHex()
        val backupJson = PortableBackup.encrypt(
            accountPrivateKeyHex = origPriv,
            walletSeedHex = origSeed,
            password = "correct-horse-battery",
            createdAtSec = 1_700_050_000L
        )

        val (otherPriv, _) = NostrKeyCrypto.generateKeyPair()
        assertTrue(FeedAccount.importKey(context, FeedKeys.parsePrivateKey(otherPriv) as FeedKeys.ParseResult.Ok))
        val activeSeedBefore = FeedAccount.walletSeedHex(context)
        assertNotNull(activeSeedBefore)

        assertEquals(
            PortableBackup.RestoreResult.WrongPassword,
            PortableBackup.decrypt(backupJson, "wrong-password")
        )
        assertEquals(otherPriv, FeedAccount.privateKeyHex(context))
        assertEquals(activeSeedBefore, FeedAccount.walletSeedHex(context))

        val tamperedCipher = backupJson.replace("\"ct\":\"", "\"ct\":\"AA")
        assertFalse(PortableBackup.decrypt(tamperedCipher, "correct-horse-battery") is PortableBackup.RestoreResult.Ok)
        val tamperedCost = backupJson.replace("\"t\":3", "\"t\":2")
        assertFalse(PortableBackup.decrypt(tamperedCost, "correct-horse-battery") is PortableBackup.RestoreResult.Ok)

        val ok = PortableBackup.decrypt(backupJson, "correct-horse-battery") as PortableBackup.RestoreResult.Ok
        assertEquals(origPriv, ok.accountPrivateKeyHex)
        assertEquals(origSeed, ok.walletSeedHex)
        assertEquals(1_700_050_000L, ok.createdAt)

        assertTrue(FeedAccount.restoreBackup(context, ok))
        assertEquals(origPub, FeedAccount.state.value.publicKeyHex)
        assertEquals(origPriv, FeedAccount.privateKeyHex(context))
        assertEquals(origSeed, FeedAccount.walletSeedHex(context))
    }

    @Test
    fun pendingProfileEditHeldWhenServerCopyNewerAndSentWhenNotNewer() {
        val (priv, pub) = NostrKeyCrypto.generateKeyPair()
        val parsed = FeedKeys.parsePrivateKey(priv) as FeedKeys.ParseResult.Ok
        assertTrue(FeedAccount.importKey(context, parsed))

        val baseAt = 1_700_100_000
        val stalePending = NostrEvent.createMetadata("""{"name":"Phone Edit"}""", pub, priv, baseAt + 5)
        db.enqueuePublish(stalePending, baseCreatedAt = baseAt)

        val newerServer = NostrEvent.createMetadata("""{"name":"Other App"}""", pub, priv, baseAt + 10)
        val itemStale = db.getPendingPublishes(pub).single { it.event.id == stalePending.id }
        assertTrue(FeedNetwork.checkPendingProfileConflict(context, itemStale, newerServer))
        val afterHold = db.getPendingPublishes(pub).single { it.event.id == stalePending.id }
        assertTrue(afterHold.heldConflict)
        assertEquals(newerServer.id, afterHold.serverEvent?.id)
        assertNotNull(FeedNetwork.profileConflict.value)

        db.clearPendingPublish(stalePending.id)
        FeedNetwork.wipe(context)
        val currentBase = baseAt + 20
        val freshPending = NostrEvent.createMetadata("""{"name":"Newer Phone Edit"}""", pub, priv, currentBase + 5)
        db.enqueuePublish(freshPending, baseCreatedAt = currentBase)
        val itemFresh = db.getPendingPublishes(pub).single { it.event.id == freshPending.id }
        assertFalse(FeedNetwork.checkPendingProfileConflict(context, itemFresh, newerServer))
        val afterFresh = db.getPendingPublishes(pub).single { it.event.id == freshPending.id }
        assertFalse(afterFresh.heldConflict)
        assertNull(FeedNetwork.profileConflict.value)
    }

    @Test
    fun nip65RelayListParsingAndOwnPublishTargets() {
        val (priv, pub) = NostrKeyCrypto.generateKeyPair()
        val parsed = FeedKeys.parsePrivateKey(priv) as FeedKeys.ParseResult.Ok
        assertTrue(FeedAccount.importKey(context, parsed))

        val rlEvent = NostrEvent.createRelayList(
            entries = listOf(
                "wss://read-only.example/" to "read",
                "wss://write-only.example" to "write",
                "wss://both.example" to null,
                "wss://extra1.example" to "write",
                "wss://extra2.example" to "write",
                "wss://extra3.example" to "write"
            ),
            publicKeyHex = pub,
            privateKeyHex = priv,
            createdAt = 1_700_200_000
        )
        assertEquals(NostrKind.RELAY_LIST, rlEvent.kind)
        assertTrue(rlEvent.isValidSignature())

        val entries = Nip65RelayList.parse(rlEvent)
        assertEquals(6, entries.size)
        val byUrl = entries.associateBy { it.url }
        assertTrue(byUrl.getValue("wss://read-only.example").read)
        assertFalse(byUrl.getValue("wss://read-only.example").write)
        assertFalse(byUrl.getValue("wss://write-only.example").read)
        assertTrue(byUrl.getValue("wss://write-only.example").write)
        assertTrue(byUrl.getValue("wss://both.example").read)
        assertTrue(byUrl.getValue("wss://both.example").write)

        db.putRelayListIfNewer(rlEvent)
        val postTargets = FeedNetwork.ownPublishRelays(context, NostrKind.TEXT_NOTE)
        assertTrue(postTargets.contains("wss://write-only.example"))
        assertTrue(postTargets.contains("wss://both.example"))
        assertFalse(postTargets.contains("wss://read-only.example"))
        assertTrue(postTargets.containsAll(FeedNetwork.relays))

        val profileTargets = FeedNetwork.ownPublishRelays(context, NostrKind.METADATA)
        assertTrue(profileTargets.contains("wss://purplepag.es"))
        assertTrue(profileTargets.contains("wss://write-only.example"))

        val capped = Nip65RelayList.capAuthorWriteRelays(entries, FeedNetwork.relays)
        assertEquals(3, capped.size)

        assertTrue(FeedAccount.createNew(context))
        val freshPub = FeedAccount.state.value.publicKeyHex!!
        val freshPriv = FeedAccount.privateKeyHex(context)!!
        assertNull(db.getRelayListEvent(freshPub))
        val note = NostrEvent.createTextNote("Hello NIP-65", freshPub, freshPriv, emptyList(), 1_700_200_100)
        FeedNetwork.publish(context, note)
        assertNotNull(db.getRelayListEvent(freshPub))
        assertTrue(db.getPendingPublishes(freshPub).any { it.event.kind == NostrKind.RELAY_LIST })
    }

    @Test
    fun connectionAdvisorTriggersOnThreeFailuresOrFifteenSecondSilenceAndRecovers() {
        ConnectionAdvisor.reset()
        ConnectionAdvisor.torEnabledProvider = { false }

        ConnectionAdvisor.recordFailure(ConnectionAdvisor.Lane.FEED_RELAYS, nowMs = 1_000L)
        assertNull(ConnectionAdvisor.banner.value)

        ConnectionAdvisor.recordFailure(ConnectionAdvisor.Lane.FEED_RELAYS, nowMs = 5_000L)
        assertNull(ConnectionAdvisor.banner.value)

        ConnectionAdvisor.recordFailure(ConnectionAdvisor.Lane.FEED_RELAYS, nowMs = 12_000L)
        assertNull(ConnectionAdvisor.banner.value)

        var retried = false
        ConnectionAdvisor.recordFailure(ConnectionAdvisor.Lane.FEED_RELAYS, nowMs = 14_000L) { retried = true }
        val b = ConnectionAdvisor.banner.value
        assertNotNull(b)
        assertEquals("Can't reach servers.", b?.message)
        assertEquals("Try Tor", b?.actionLabel)
        assertFalse(b!!.turnOffTor)
        assertTrue(b.turnOnTor)

        ConnectionAdvisor.recordSuccess(ConnectionAdvisor.Lane.FEED_RELAYS)
        assertNull(ConnectionAdvisor.banner.value)

        ConnectionAdvisor.torEnabledProvider = { true }
        ConnectionAdvisor.onWaitStarted(ConnectionAdvisor.Lane.MESSAGES, nowMs = 20_000L) { retried = true }
        ConnectionAdvisor.checkStall(nowMs = 34_999L)
        assertNull(ConnectionAdvisor.banner.value)
        ConnectionAdvisor.checkStall(nowMs = 35_000L)
        val torBanner = ConnectionAdvisor.banner.value
        assertNotNull(torBanner)
        assertEquals("Servers not responding over Tor.", torBanner?.message)
        assertEquals("Turn off Tor", torBanner?.actionLabel)
        assertTrue(torBanner!!.turnOffTor)

        var torDisabled = false
        ConnectionAdvisor.performAction(nowMs = 36_000L) { torDisabled = true }
        assertTrue(torDisabled)
        assertTrue(retried)
        assertNull(ConnectionAdvisor.banner.value)
        ConnectionAdvisor.reset()
    }

    @Test
    fun connectionAdvisorIgnoresFailuresWhenOneRelayWorksAndKeepsBannerOnWindowEnd() {
        ConnectionAdvisor.reset()
        ConnectionAdvisor.torEnabledProvider = { true }

        ConnectionAdvisor.recordFailure(ConnectionAdvisor.Lane.FEED_RELAYS, nowMs = 1_000L, anyRelayWorking = true)
        ConnectionAdvisor.recordFailure(ConnectionAdvisor.Lane.FEED_RELAYS, nowMs = 2_000L, anyRelayWorking = true)
        ConnectionAdvisor.recordFailure(ConnectionAdvisor.Lane.FEED_RELAYS, nowMs = 3_000L, anyRelayWorking = true)
        assertNull(ConnectionAdvisor.banner.value)

        ConnectionAdvisor.recordFailure(ConnectionAdvisor.Lane.FEED_RELAYS, nowMs = 4_000L, anyRelayWorking = false)
        ConnectionAdvisor.recordFailure(ConnectionAdvisor.Lane.FEED_RELAYS, nowMs = 5_000L, anyRelayWorking = false)
        ConnectionAdvisor.recordFailure(ConnectionAdvisor.Lane.FEED_RELAYS, nowMs = 6_000L, anyRelayWorking = false)
        val firstBanner = ConnectionAdvisor.banner.value
        assertNotNull(firstBanner)
        assertTrue(firstBanner!!.turnOffTor)

        ConnectionAdvisor.onWindowEnded(ConnectionAdvisor.Lane.FEED_RELAYS)
        assertNotNull(ConnectionAdvisor.banner.value)

        ConnectionAdvisor.performAction(nowMs = 7_000L) { }
        assertNull(ConnectionAdvisor.banner.value)
        ConnectionAdvisor.checkStall(nowMs = 25_000L)
        val secondBanner = ConnectionAdvisor.banner.value
        assertNotNull(secondBanner)
        assertFalse(secondBanner!!.turnOffTor)
        assertEquals("Retry", secondBanner.actionLabel)

        ConnectionAdvisor.recordSuccess(ConnectionAdvisor.Lane.FEED_RELAYS)
        assertNull(ConnectionAdvisor.banner.value)
        ConnectionAdvisor.reset()
    }

    @Test
    fun outboxStopsRetryingPermanentRejectionsPrunesOldEventsAndRoutesKind3ToProfileRelays() {
        val (priv, pub) = NostrKeyCrypto.generateKeyPair()
        assertTrue(FeedAccount.importKey(context, FeedKeys.parsePrivateKey(priv) as FeedKeys.ParseResult.Ok))

        assertFalse(FeedDatabase.isPermanentRelayRejection("rate-limited: slow down"))
        assertFalse(FeedDatabase.isPermanentRelayRejection("AUTH-REQUIRED: please authenticate"))
        assertTrue(FeedDatabase.isPermanentRelayRejection("blocked: policy"))
        assertTrue(FeedDatabase.isPermanentRelayRejection("invalid: bad sig"))

        val note = NostrEvent.createTextNote("Outbox test", pub, priv, emptyList(), 1_700_300_000)
        db.enqueuePublish(note, queuedAtMs = 1_000_000_000L)

        db.recordRelayOk(note.id, "wss://temp.relay", accepted = false, message = "rate-limited: try again")
        var item = db.getPendingPublishes(pub).single { it.event.id == note.id }
        assertTrue(item.rejectedRelays.isEmpty())

        db.recordRelayOk(note.id, "wss://perm.relay", accepted = false, message = "blocked: not allowed")
        item = db.getPendingPublishes(pub).single { it.event.id == note.id }
        assertTrue("wss://perm.relay" in item.rejectedRelays)

        val nowMs = 2_000_000_000_000L
        val eightDaysAgoMs = nowMs - 8L * 24 * 3600 * 1000L
        val freshNote = NostrEvent.createTextNote("Fresh note", pub, priv, emptyList(), 1_700_300_010)
        val oldProfile = NostrEvent.createMetadata("""{"name":"Old"}""", pub, priv, 1_700_300_001)
        val oldContacts = NostrEvent.createContactList(listOf(pub), pub, priv, 1_700_300_002)
        db.enqueuePublish(freshNote, queuedAtMs = nowMs - 1_000L)
        db.enqueuePublish(oldProfile, queuedAtMs = eightDaysAgoMs)
        db.enqueuePublish(oldContacts, queuedAtMs = eightDaysAgoMs)

        val pruned = db.pruneExpiredOutbox(nowMs = nowMs)
        assertEquals(1, pruned)
        val remainingIds = db.getPendingPublishes(pub).map { it.event.id }.toSet()
        assertFalse(note.id in remainingIds)
        assertTrue(freshNote.id in remainingIds)
        assertTrue(oldProfile.id in remainingIds)
        assertTrue(oldContacts.id in remainingIds)

        assertEquals(
            FeedNetwork.ownPublishRelays(context, NostrKind.METADATA),
            FeedNetwork.ownPublishRelays(context, NostrKind.CONTACTS)
        )
    }

    @Test
    fun followSyncEmptyListRequiresPurplepagesOrAllTargetRelaysEose() {
        val targetRelays = listOf("wss://relay.damus.io", "wss://nos.lol", "wss://purplepag.es")
        assertFalse(
            FeedNetwork.canConfirmEmptyContactList(
                targetRelays = targetRelays,
                eoseRelays = setOf("wss://relay.damus.io")
            )
        )
        assertTrue(
            FeedNetwork.canConfirmEmptyContactList(
                targetRelays = targetRelays,
                eoseRelays = setOf("wss://purplepag.es")
            )
        )
        assertTrue(
            FeedNetwork.canConfirmEmptyContactList(
                targetRelays = listOf("wss://relay.damus.io", "wss://nos.lol"),
                eoseRelays = setOf("wss://relay.damus.io", "wss://nos.lol"),
                directoryRelays = emptyList()
            )
        )
    }

    @Test
    fun followButtonReportsCheckingAndErrorWhenUnsynced() {
        val (priv, _) = NostrKeyCrypto.generateKeyPair()
        val (_, targetPub) = NostrKeyCrypto.generateKeyPair()
        assertEquals(FollowResult.INVALID_KEY, FeedNetwork.toggleFollow(context, "not-a-pubkey"))

        assertTrue(FeedAccount.importKey(context, FeedKeys.parsePrivateKey(priv) as FeedKeys.ParseResult.Ok))
        assertFalse(FeedAccount.isFollowsSynced(context))

        assertEquals(FollowResult.CHECKING, FeedNetwork.toggleFollow(context, targetPub))
        val deadline = System.currentTimeMillis() + 3_000
        while ((FeedNetwork.followSyncing.value || FeedNetwork.followError.value == null) && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        assertFalse(FeedNetwork.followSyncing.value)
        assertEquals("Can't reach servers. Try again in a moment.", FeedNetwork.followError.value)
        assertTrue(db.getFollows().isEmpty())

        FeedAccount.markFollowsSynced(context, true)
        assertEquals(FollowResult.UPDATED, FeedNetwork.toggleFollow(context, targetPub))
        assertNull(FeedNetwork.followError.value)
        assertEquals(setOf(targetPub), db.getFollows())
    }

    @Test
    fun incomingKind5DeletionRemovesInteractionOnlyIfSameAuthor() {
        val (authorPriv, authorPub) = NostrKeyCrypto.generateKeyPair()
        val (alicePriv, alicePub) = NostrKeyCrypto.generateKeyPair()
        val (malloryPriv, malloryPub) = NostrKeyCrypto.generateKeyPair()
        val now = (System.currentTimeMillis() / 1000).toInt()
        val note = NostrEvent.createTextNote("Target post", authorPub, authorPriv, emptyList(), now - 60)
        db.putPost(FeedPost(note.id, authorPub, note.createdAt, note.content), note)

        val likeEv = NostrEvent.createReaction(note.id, authorPub, "+", alicePub, alicePriv, now - 30)
        val repostEv = NostrEvent.createRepost(note.id, authorPub, note.toJsonString(), alicePub, alicePriv, now - 25)
        val tipEv = NostrEvent.createKaspaTipReceipt(note.id, authorPub, "kaspa:qp...", 100_000_000L, "a".repeat(64), "", alicePub, alicePriv, now - 20)

        FeedNetwork.processInteractionOrReplyEvent(context, likeEv, null)
        FeedNetwork.processInteractionOrReplyEvent(context, repostEv, null)
        db.recordInteraction(tipEv.id, note.id, alicePub, NostrKind.KASPA_TIP_RECEIPT, "100000000", tipEv.createdAt)

        var s = db.getPostStats(listOf(note.id), viewerPubkey = null)[note.id]!!
        assertEquals(1, s.likeCount)
        assertEquals(1, s.repostCount)
        assertEquals(1, s.tipCount)

        val forgedDel = NostrEvent.createDeletion(listOf(likeEv.id, repostEv.id), null, "", malloryPub, malloryPriv, now - 10)
        FeedNetwork.processInteractionOrReplyEvent(context, forgedDel, null)
        s = db.getPostStats(listOf(note.id), viewerPubkey = null)[note.id]!!
        assertEquals(1, s.likeCount)
        assertEquals(1, s.repostCount)

        val undoLike = NostrEvent.createDeletion(listOf(likeEv.id, tipEv.id), NostrKind.REACTION, "", alicePub, alicePriv, now - 5)
        FeedNetwork.processInteractionOrReplyEvent(context, undoLike, null)
        assertEquals(0, FeedNetwork.stats.value[note.id]?.likeCount)
        assertEquals(1, FeedNetwork.stats.value[note.id]?.repostCount)
        assertEquals(1, FeedNetwork.stats.value[note.id]?.tipCount)

        val undoRepost = NostrEvent.createDeletion(listOf(repostEv.id), NostrKind.REPOST, "", alicePub, alicePriv, now - 2)
        FeedNetwork.processInteractionOrReplyEvent(context, undoRepost, null)
        assertEquals(0, FeedNetwork.stats.value[note.id]?.likeCount)
        assertEquals(0, FeedNetwork.stats.value[note.id]?.repostCount)
    }

    @Test
    fun repostNeverEmbedsUnsignedOrInvalidPostJson() {
        val (authorPriv, authorPub) = NostrKeyCrypto.generateKeyPair()
        val (reposterPriv, reposterPub) = NostrKeyCrypto.generateKeyPair()
        assertTrue(FeedAccount.importKey(context, FeedKeys.parsePrivateKey(reposterPriv) as FeedKeys.ParseResult.Ok))

        val now = (System.currentTimeMillis() / 1000).toInt()
        val signedNote = NostrEvent.createTextNote("Signed original", authorPub, authorPriv, emptyList(), now - 60)
        val unsignedCopy = signedNote.copy(sig = null)
        val tamperedCopy = signedNote.copy(content = "Tampered content")

        assertEquals(signedNote.toJsonString(), FeedNetwork.validatedRepostContent(signedNote.toJsonString()))
        assertEquals("", FeedNetwork.validatedRepostContent(unsignedCopy.toJsonString()))
        assertEquals("", FeedNetwork.validatedRepostContent(tamperedCopy.toJsonString()))
        assertEquals("", FeedNetwork.validatedRepostContent("{not json"))
        assertEquals("", FeedNetwork.validatedRepostContent(null))

        val feedPost = FeedPost(signedNote.id, authorPub, signedNote.createdAt, signedNote.content)
        db.putPost(feedPost, unsignedCopy)
        assertTrue(FeedNetwork.repost(context, feedPost))
        val queued = db.getPendingPublishes(reposterPub).single { it.event.kind == NostrKind.REPOST }.event
        assertEquals("", queued.content)
    }

    @Test
    fun backNavigationRestoresPreviousScreensAndClosesChatFirst() {
        ShellNavigator.select(Tab.HOME)
        assertFalse(ShellNavigator.canGoBack)
        ShellNavigator.openThread("p1")
        assertTrue(ShellNavigator.canGoBack)
        ShellNavigator.openViewer("alice")
        assertTrue(ShellNavigator.handleBack { false })
        assertEquals(Overlay.THREAD, ShellNavigator.overlay)
        assertEquals("p1", ShellNavigator.threadPostId)
        assertTrue(ShellNavigator.handleBack { false })
        assertNull(ShellNavigator.overlay)
        assertEquals(Tab.HOME, ShellNavigator.tab)
        assertFalse(ShellNavigator.handleBack { false })

        ShellNavigator.select(Tab.SEARCH)
        ShellNavigator.openViewer("bob")
        ShellNavigator.openThread("p2")
        assertTrue(ShellNavigator.handleBack { false })
        assertEquals(Overlay.PROFILE_VIEWER, ShellNavigator.overlay)
        assertEquals("bob", ShellNavigator.viewerKey)
        assertTrue(ShellNavigator.handleBack { false })
        assertNull(ShellNavigator.overlay)
        assertEquals(Tab.SEARCH, ShellNavigator.tab)
        assertTrue(ShellNavigator.handleBack { false })
        assertEquals(Tab.HOME, ShellNavigator.tab)
        assertFalse(ShellNavigator.handleBack { false })

        ShellNavigator.open(Overlay.MY_PROFILE)
        ShellNavigator.open(Overlay.EDIT_PROFILE)
        ShellNavigator.open(Overlay.WALLET)
        assertTrue(ShellNavigator.handleBack { false })
        assertEquals(Overlay.EDIT_PROFILE, ShellNavigator.overlay)
        assertTrue(ShellNavigator.handleBack { false })
        assertEquals(Overlay.MY_PROFILE, ShellNavigator.overlay)
        assertTrue(ShellNavigator.handleBack { false })
        assertNull(ShellNavigator.overlay)
        assertEquals(Tab.HOME, ShellNavigator.tab)

        ShellNavigator.select(Tab.SEARCH)
        ShellNavigator.openViewer("carol")
        var dmOpen = true
        ShellNavigator.select(Tab.MESSAGES)
        assertEquals(Tab.MESSAGES, ShellNavigator.tab)
        assertNull(ShellNavigator.overlay)
        assertTrue(ShellNavigator.handleBack { if (dmOpen) { dmOpen = false; true } else false })
        assertFalse(dmOpen)
        assertEquals(Tab.MESSAGES, ShellNavigator.tab)
        assertTrue(ShellNavigator.handleBack { false })
        assertEquals(Overlay.PROFILE_VIEWER, ShellNavigator.overlay)
        assertEquals("carol", ShellNavigator.viewerKey)

        ShellNavigator.reset()
        ShellNavigator.openWelcome(WelcomeStep.IMPORT)
        ShellNavigator.welcomeVisible = true
        assertTrue(ShellNavigator.handleBack { false })
        assertEquals(WelcomeStep.INTRO, ShellNavigator.welcomeStep)
        assertTrue(ShellNavigator.handleBack { false })
        assertFalse(ShellNavigator.welcomeForced)
        ShellNavigator.reset()
    }

    @Test
    fun nostrRelayManagerConcurrentConnectAndModifyDoesNotThrow() {
        val manager = RelayPool::class.java.getDeclaredConstructor().apply {
            isAccessible = true
        }.newInstance()
        manager.disconnect()

        val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
        val latch = java.util.concurrent.CountDownLatch(4)
        val threads = (0 until 4).map { worker ->
            Thread {
                try {
                    val urls = (0 until 8).map { idx -> "wss://test-${worker}-${idx}.invalid" }
                    repeat(40) {
                        manager.connectToRelays(urls)
                        manager.relays.value.forEach { it.url }
                        manager.releaseRelays(urls)
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                } finally {
                    latch.countDown()
                }
            }.apply { start() }
        }
        assertTrue(latch.await(15, java.util.concurrent.TimeUnit.SECONDS))
        threads.forEach { it.join() }
        assertNull(failure.get())
    }

    @Test
    fun relayListAutoPublishWaitsForConfirmedEmptyLookupOnImportedAccount() {
        val (priv1, pub1) = NostrKeyCrypto.generateKeyPair()
        assertTrue(FeedAccount.importKey(context, FeedKeys.parsePrivateKey(priv1) as FeedKeys.ParseResult.Ok))
        assertFalse(FeedAccount.isRelayListSynced(context))

        val note1 = NostrEvent.createTextNote("While lookup pending", pub1, priv1, emptyList(), 1_700_500_000)
        FeedNetwork.publish(context, note1)
        assertNull(db.getRelayListEvent(pub1))
        assertTrue(db.getPendingPublishes(pub1).none { it.event.kind == NostrKind.RELAY_LIST })

        assertFalse(
            FeedNetwork.canConfirmEmptyRelayList(
                targetRelays = listOf("wss://relay.damus.io", "wss://nos.lol", "wss://purplepag.es"),
                eoseRelays = setOf("wss://relay.damus.io")
            )
        )
        assertTrue(
            FeedNetwork.canConfirmEmptyRelayList(
                targetRelays = listOf("wss://relay.damus.io", "wss://nos.lol", "wss://purplepag.es"),
                eoseRelays = setOf("wss://purplepag.es")
            )
        )

        FeedAccount.markRelayListSynced(context, true)
        val note2 = NostrEvent.createTextNote("After confirmed empty", pub1, priv1, emptyList(), 1_700_500_010)
        FeedNetwork.publish(context, note2)
        val queuedRelayLists = db.getPendingPublishes(pub1).filter { it.event.kind == NostrKind.RELAY_LIST }
        assertEquals(1, queuedRelayLists.size)

        val note3 = NostrEvent.createTextNote("Third note", pub1, priv1, emptyList(), 1_700_500_020)
        FeedNetwork.publish(context, note3)
        assertEquals(1, db.getPendingPublishes(pub1).count { it.event.kind == NostrKind.RELAY_LIST })

        val (priv2, pub2) = NostrKeyCrypto.generateKeyPair()
        assertTrue(FeedAccount.importKey(context, FeedKeys.parsePrivateKey(priv2) as FeedKeys.ParseResult.Ok))
        val customRl = NostrEvent.createRelayList(
            entries = listOf("wss://custom.relay" to null),
            publicKeyHex = pub2,
            privateKeyHex = priv2,
            createdAt = 1_700_500_030
        )
        db.putRelayListIfNewer(customRl)
        FeedAccount.markRelayListSynced(context, true)
        FeedNetwork.publish(context, NostrEvent.createTextNote("Keep custom", pub2, priv2, emptyList(), 1_700_500_040))
        assertEquals(customRl.id, db.getRelayListEvent(pub2)?.id)
        assertTrue(db.getPendingPublishes(pub2).none { it.event.kind == NostrKind.RELAY_LIST })
    }

    @Test
    fun overlayOpenOverNearbyChannelClosesOverlayFirstAndKeepsChannel() {
        ShellNavigator.select(Tab.NEARBY)
        var nearbyChannelOpen = true
        ShellNavigator.openViewer("alice")
        assertTrue(ShellNavigator.handleBack { if (nearbyChannelOpen) { nearbyChannelOpen = false; true } else false })
        assertNull(ShellNavigator.overlay)
        assertEquals(Tab.NEARBY, ShellNavigator.tab)
        assertTrue(nearbyChannelOpen)

        assertTrue(ShellNavigator.handleBack { if (nearbyChannelOpen) { nearbyChannelOpen = false; true } else false })
        assertFalse(nearbyChannelOpen)
        assertEquals(Tab.NEARBY, ShellNavigator.tab)
    }

    @Test
    fun removeAccountThenGetStartedImportAndCreateNewNavigationAndCrashReporter() = runBlocking {
        val (priv1, _) = NostrKeyCrypto.generateKeyPair()
        val (priv2, pub2) = NostrKeyCrypto.generateKeyPair()
        assertTrue(FeedAccount.importKey(context, FeedKeys.parsePrivateKey(priv1) as FeedKeys.ParseResult.Ok))

        assertTrue(FeedAccount.remove(context))
        assertFalse(FeedAccount.state.value.hasAccount)
        assertNull(NostrIdentityBridge.getCurrentNostrIdentity(context))

        assertTrue(FeedAccount.importKey(context, FeedKeys.parsePrivateKey(priv2) as FeedKeys.ParseResult.Ok))
        assertEquals(pub2, FeedAccount.state.value.publicKeyHex)
        assertNull(ShellNavigator.overlay)

        ShellNavigator.openViewer(pub2)
        ShellNavigator.openThread("p_repro")
        ShellNavigator.openCompose("p_repro")
        ShellNavigator.open(Overlay.MY_PROFILE)
        assertTrue(ShellNavigator.handleBack { false })
        assertEquals(Overlay.COMPOSE_POST, ShellNavigator.overlay)
        assertTrue(ShellNavigator.handleBack { false })
        assertEquals(Overlay.THREAD, ShellNavigator.overlay)
        assertTrue(ShellNavigator.handleBack { false })
        assertEquals(Overlay.PROFILE_VIEWER, ShellNavigator.overlay)
        assertTrue(ShellNavigator.handleBack { false })
        assertNull(ShellNavigator.overlay)

        assertTrue(FeedAccount.remove(context))
        assertTrue(FeedAccount.createNew(context))
        assertTrue(FeedAccount.state.value.hasAccount)
        assertNull(ShellNavigator.overlay)

        val written = CrashReporter.writeReport(context, RuntimeException("boom"))
        assertTrue(written.contains("boom"))
        val loaded = CrashReporter.loadPendingReport(context)
        assertNotNull(loaded)
        assertEquals(loaded, CrashReporter.pendingReport.value)
        CrashReporter.dismiss(context)
        assertNull(CrashReporter.pendingReport.value)
        assertNull(CrashReporter.loadPendingReport(context))
    }

    @Test
    fun portableBackupRequiresAtLeastTenCharacterPassword() {
        val (priv, _) = NostrKeyCrypto.generateKeyPair()
        val seed = AccountBinding.generateWalletSeedHex()

        assertFalse(PortableBackup.isPasswordStrongEnough("123456789"))
        assertFalse(PortableBackup.isPasswordStrongEnough("          "))
        assertTrue(PortableBackup.isPasswordStrongEnough("1234567890"))

        var rejected = false
        try {
            PortableBackup.encrypt(priv, seed, "shortpass", memoryPowOfTwo = 10, iterations = 1)
        } catch (_: IllegalArgumentException) {
            rejected = true
        }
        assertTrue(rejected)

        val okBlob = PortableBackup.encrypt(priv, seed, "1234567890", memoryPowOfTwo = 10, iterations = 1)
        assertTrue(PortableBackup.decrypt(okBlob, "1234567890") is PortableBackup.RestoreResult.Ok)
    }

    @Test
    fun restoreBackupRollsBackAccountKeyIfWalletSeedWriteFails() = runBlocking {
        val (priv1, pub1) = NostrKeyCrypto.generateKeyPair()
        assertTrue(FeedAccount.importKey(context, FeedKeys.parsePrivateKey(priv1) as FeedKeys.ParseResult.Ok))
        val seed1 = FeedAccount.walletSeedHex(context)
        assertNotNull(seed1)

        val (priv2, _) = NostrKeyCrypto.generateKeyPair()
        val seed2 = AccountBinding.generateWalletSeedHex()
        val backup2 = PortableBackup.RestoreResult.Ok(priv2, seed2, 1_700_600_000L)

        FeedAccount.beforeWalletSeedWriteHookForTests = {
            throw RuntimeException("simulated second write failure")
        }
        val restored = try {
            FeedAccount.restoreBackup(context, backup2)
        } finally {
            FeedAccount.beforeWalletSeedWriteHookForTests = null
        }

        assertFalse(restored)
        assertEquals(priv1, FeedAccount.privateKeyHex(context))
        assertEquals(pub1, FeedAccount.state.value.publicKeyHex)
        assertEquals(seed1, FeedAccount.walletSeedHex(context))
    }

    @Test
    fun searchAndPublicFieldsRejectNsecAndOwnHexSecretKey() {
        val (priv, pub) = NostrKeyCrypto.generateKeyPair()
        val (_, otherPub) = NostrKeyCrypto.generateKeyPair()
        assertTrue(FeedAccount.importKey(context, FeedKeys.parsePrivateKey(priv) as FeedKeys.ParseResult.Ok))

        val nsec = FeedKeys.nsecOf(priv)
        val (safeNsec, warnNsec) = FeedKeys.guardPublicInput(nsec, pub)
        assertEquals("", safeNsec)
        assertEquals(FeedKeys.SECRET_KEY_WARNING, warnNsec)
        assertEquals(
            FeedKeys.PublicParseResult.Error(FeedKeys.Problem.SECRET_KEY_GIVEN),
            FeedKeys.parsePublicKey(nsec, pub)
        )

        val (safeHex, warnHex) = FeedKeys.guardPublicInput(priv, pub)
        assertEquals("", safeHex)
        assertEquals(FeedKeys.SECRET_KEY_WARNING, warnHex)
        assertEquals(
            FeedKeys.PublicParseResult.Error(FeedKeys.Problem.SECRET_KEY_GIVEN),
            FeedKeys.parsePublicKey(priv, pub)
        )

        val (safeOther, warnOther) = FeedKeys.guardPublicInput(otherPub, pub)
        assertEquals(otherPub, safeOther)
        assertNull(warnOther)
        assertEquals(
            FeedKeys.PublicParseResult.Ok(otherPub),
            FeedKeys.parsePublicKey(otherPub, pub)
        )
    }

    @Test
    fun portableBackupRejectsExcessiveArgon2ParametersAndRedactsToString() {
        val (priv, _) = NostrKeyCrypto.generateKeyPair()
        val seed = AccountBinding.generateWalletSeedHex()
        val okBlob = PortableBackup.encrypt(priv, seed, "1234567890", memoryPowOfTwo = 10, iterations = 1, parallelism = 1)

        val tooMuchMem = com.google.gson.JsonParser.parseString(okBlob).asJsonObject.apply {
            addProperty("m", 17)
        }.toString()
        val tooManyIters = com.google.gson.JsonParser.parseString(okBlob).asJsonObject.apply {
            addProperty("t", 4)
        }.toString()
        val tooManyLanes = com.google.gson.JsonParser.parseString(okBlob).asJsonObject.apply {
            addProperty("p", 2)
        }.toString()

        assertEquals(PortableBackup.RestoreResult.InvalidFile, PortableBackup.decrypt(tooMuchMem, "1234567890"))
        assertEquals(PortableBackup.RestoreResult.InvalidFile, PortableBackup.decrypt(tooManyIters, "1234567890"))
        assertEquals(PortableBackup.RestoreResult.InvalidFile, PortableBackup.decrypt(tooManyLanes, "1234567890"))
        assertEquals(
            PortableBackup.RestoreResult.InvalidFile,
            PortableBackup.decrypt("a".repeat(PortableBackup.MAX_BACKUP_BYTES + 1), "1234567890")
        )
        listOf(
            """{"v":null,"kdf":"argon2id","m":10,"t":1,"p":1,"salt":"a","nonce":"b","ct":"c"}""",
            """{"v":[1],"kdf":"argon2id","m":10,"t":1,"p":1,"salt":"a","nonce":"b","ct":"c"}""",
            """{"v":1,"kdf":true,"m":10,"t":1,"p":1,"salt":"a","nonce":"b","ct":"c"}""",
            """{"v":1,"kdf":"argon2id","m":10.5,"t":1,"p":1,"salt":"a","nonce":"b","ct":"c"}""",
            """{"v":1,"kdf":"argon2id","m":{"x":10},"t":1,"p":1,"salt":"a","nonce":"b","ct":"c"}"""
        ).forEach { bad ->
            assertEquals(PortableBackup.RestoreResult.InvalidFile, PortableBackup.decrypt(bad, "1234567890"))
        }

        val okResult = PortableBackup.decrypt(okBlob, "1234567890") as PortableBackup.RestoreResult.Ok
        val okString = okResult.toString()
        assertFalse(okString.contains(priv, ignoreCase = true))
        assertFalse(okString.contains(seed, ignoreCase = true))

        val parsedKey = FeedKeys.parsePrivateKey(priv) as FeedKeys.ParseResult.Ok
        assertFalse(parsedKey.toString().contains(priv, ignoreCase = true))
        val nostrId = NostrIdentity.fromPrivateKey(priv)
        assertFalse(nostrId.toString().contains(priv, ignoreCase = true))

        val wallet = KaspaWalletKey.fromWalletSeedHex(seed)!!
        val walletPrivHex = wallet.privateKey.joinToString("") { "%02x".format(it) }
        val cacheString = FeedAccount.WalletKeyCacheEntry("digest-placeholder", wallet).toString()
        assertFalse(cacheString.contains(seed, ignoreCase = true))
        assertFalse(cacheString.contains(walletPrivHex, ignoreCase = true))
        assertFalse(cacheString.contains(wallet.recoveryWords.first(), ignoreCase = false))
    }

    @Test
    fun nsecImportPreservesWalletBackedUpFlagAndDoneCheckRequires24Words() {
        assertFalse(WalletHostLogic.shouldMarkWalletBackedUpOnDone(emptyList()))
        assertFalse(WalletHostLogic.shouldMarkWalletBackedUpOnDone(List(23) { "abandon" }))
        assertTrue(WalletHostLogic.shouldMarkWalletBackedUpOnDone(List(24) { "abandon" }))

        assertTrue(FeedAccount.createNew(context))
        assertFalse(FeedAccount.state.value.walletBackedUp)
        val originalSeed = FeedAccount.walletSeedHex(context)!!
        FeedAccount.markWalletBackedUp(context)
        assertTrue(FeedAccount.state.value.walletBackedUp)

        val (importedPriv, _) = NostrKeyCrypto.generateKeyPair()
        val parsed = FeedKeys.parsePrivateKey(importedPriv) as FeedKeys.ParseResult.Ok
        assertTrue(FeedAccount.importKey(context, parsed))

        assertEquals(originalSeed, FeedAccount.walletSeedHex(context))
        assertTrue(FeedAccount.state.value.walletBackedUp)

        FeedAccount.resetForTests()
        FeedAccount.ensureInit(context)
        assertTrue(FeedAccount.state.value.walletBackedUp)
    }
}
