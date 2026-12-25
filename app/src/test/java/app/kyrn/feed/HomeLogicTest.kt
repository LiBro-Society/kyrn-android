package app.kyrn.feed

import app.kyrn.feed.FeedDatabase.PendingPublish
import app.kyrn.feed.media.PicturePolicy
import app.kyrn.feed.media.PictureSettings
import app.kyrn.nostr.NostrEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeLogicTest {
    private fun post(id: String, author: String, at: Int, text: String = "hello there $id", reply: String? = null) =
        FeedPost(id = id, pubkey = author, createdAt = at, text = text, replyToId = reply)

    private fun pending(via: String? = null, accepted: Set<String> = emptySet(), held: Boolean = false) = PendingPublish(
        event = NostrEvent(id = "e", pubkey = "p", createdAt = 1, kind = 1, tags = emptyList(), content = "x", sig = "s"),
        acceptedRelays = accepted,
        lastError = null,
        queuedAtMs = 0,
        heldConflict = held,
        viaGatewayPeerId = via
    )

    @Test
    fun newAccountWithNoFollowsSeesTheStarterPack() {
        val posts = listOf(post("1", "starter", 10), post("2", "stranger", 20))
        val out = ForYouRanker.rank(posts, listOf("starter"), emptySet(), emptyMap(), me = "me")
        assertEquals(listOf("1"), out.map { it.id })
    }

    @Test
    fun followOfFollowNeedsAtLeastTwoOfYourFollows() {
        val follows = setOf("a", "b", "c")
        val lists = mapOf("a" to setOf("x", "y"), "b" to setOf("x"), "c" to emptySet<String>())
        val w = ForYouRanker.authorWeights(emptyList(), follows, lists, me = "me")
        assertEquals(mapOf("x" to 2), w)
    }

    @Test
    fun followOfFollowOutranksStarterAndMoreSupportRanksHigher() {
        val follows = setOf("a", "b", "c")
        val lists = mapOf("a" to setOf("x", "z"), "b" to setOf("x", "z"), "c" to setOf("x"))
        val posts = listOf(
            post("s", "starter", 100),
            post("z", "z", 50),
            post("x", "x", 10)
        )
        val out = ForYouRanker.rank(posts, listOf("starter"), follows, lists, me = "me")
        assertEquals(listOf("x", "z", "s"), out.map { it.id })
    }

    @Test
    fun sameWeightIsNewestFirst() {
        val out = ForYouRanker.rank(
            listOf(post("old", "s1", 1), post("new", "s2", 9)),
            listOf("s1", "s2"), emptySet(), emptyMap(), me = null
        )
        assertEquals(listOf("new", "old"), out.map { it.id })
    }

    @Test
    fun atMostThreePostsPerAuthorAndTheyAreTheNewest() {
        val posts = (1..6).map { post("p$it", "s", it) }
        val out = ForYouRanker.rank(posts, listOf("s"), emptySet(), emptyMap(), me = null)
        assertEquals(listOf("p6", "p5", "p4"), out.map { it.id })
    }

    @Test
    fun neverShowsOwnPostsRepliesOrPeopleYouAlreadyFollowAsSuggestions() {
        val follows = setOf("a", "b")
        val lists = mapOf("a" to setOf("me", "b", "x"), "b" to setOf("me", "x"))
        val w = ForYouRanker.authorWeights(listOf("me"), follows, lists, me = "me")
        assertEquals(mapOf("x" to 2), w)
        val out = ForYouRanker.rank(
            listOf(post("r", "x", 5, reply = "root"), post("mine", "me", 6), post("ok", "x", 4)),
            emptyList(), follows, lists, me = "me"
        )
        assertEquals(listOf("ok"), out.map { it.id })
    }

    @Test
    fun junkPostsAreDropped() {
        val blob = "A".repeat(400)
        val out = ForYouRanker.rank(listOf(post("junk", "s", 1, text = blob), post("fine", "s", 2)), listOf("s"), emptySet(), emptyMap(), me = null)
        assertEquals(listOf("fine"), out.map { it.id })
    }

    @Test
    fun suggestionsAreTheBestSupportedAndCapped() {
        val follows = setOf("a", "b", "c")
        val lists = mapOf(
            "a" to setOf("p", "q", "r", "s"), "b" to setOf("p", "q", "r", "s"), "c" to setOf("p", "q")
        )
        assertEquals(listOf("p", "q", "r"), ForYouRanker.suggestions(follows, lists, me = null, limit = 3))
    }

    @Test
    fun statusTextFollowsTheOutboxState() {
        assertEquals(PostStatusKind.NONE, OutboxStatus.statusFor(null))
        assertEquals(PostStatusKind.WAITING, OutboxStatus.statusFor(pending()))
        assertEquals(PostStatusKind.VIA_NEARBY, OutboxStatus.statusFor(pending(via = "peer")))
        assertEquals(PostStatusKind.NONE, OutboxStatus.statusFor(pending(accepted = setOf("wss://r"))))
        assertEquals(PostStatusKind.NONE, OutboxStatus.statusFor(pending(held = true)))
        assertEquals(PostStatusKind.WAITING_FOR_PHOTO, OutboxStatus.statusFor(null, waitingForPhoto = true))
    }

    @Test
    fun onlyVerifiedReceiptsCountTowardTipTotals() {
        val totals = TipTotals.perPost(
            listOf(
                TipTotals.Receipt("p1", 100_000_000L, verified = true),
                TipTotals.Receipt("p1", 50_000_000L, verified = true),
                TipTotals.Receipt("p1", 900_000_000L, verified = false),
                TipTotals.Receipt("p2", 20_000_000L, verified = false)
            )
        )
        assertEquals(150_000_000L, totals["p1"])
        assertFalse(totals.containsKey("p2"))
    }

    @Test
    fun tipTotalTextHasUpToTwoDecimals() {
        assertEquals("0", TipTotals.text(0))
        assertEquals("14", TipTotals.text(1_400_000_000L))
        assertEquals("1.5", TipTotals.text(150_000_000L))
        assertEquals("0.25", TipTotals.text(25_000_000L))
        assertEquals("63.05", TipTotals.text(6_305_000_000L))
    }

    @Test
    fun newPostsAreThoseNewerThanTheNewestShown() {
        val shown = listOf(post("a", "x", 10), post("b", "x", 5))
        val live = shown + listOf(post("c", "y", 20), post("d", "y", 7), post("e", "y", 11))
        assertEquals(2, NewPostsLogic.newCount(shown, live))
        assertEquals(0, NewPostsLogic.newCount(emptyList(), live))
    }

    private val friendA = "a".repeat(64)
    private val friendB = "b".repeat(64)
    private val fof = "c".repeat(64)
    private val outsider = "d".repeat(64)
    private val hour = 3600

    private fun like(actor: String) = Engagement(actor, EngagementKind.LIKE)

    @Test
    fun decayHalvesEveryTwelveHours() {
        assertEquals(1.0, Popularity.decay(0), 1e-9)
        assertEquals(0.5, Popularity.decay(12L * hour), 1e-9)
        assertEquals(0.25, Popularity.decay(24L * hour), 1e-9)
        assertEquals(1.0, Popularity.decay(-500), 1e-9)
    }

    @Test
    fun engagementFromYourNetworkLiftsAnOlderPost() {
        val follows = setOf(friendA, friendB)
        val lists = mapOf(friendA to setOf(fof))
        val now = 1_000_000L
        val older = post("older", "s1", (now - 6L * hour).toInt())
        val newer = post("newer", "s2", (now - 1L * hour).toInt())
        val engagement = mapOf(
            "older" to listOf(like(friendA), Engagement(friendB, EngagementKind.REPOST), Engagement(fof, EngagementKind.TIP))
        )
        val out = ForYouRanker.rank(listOf(older, newer), listOf("s1", "s2"), follows, lists, me = "me", engagement = engagement, nowSeconds = now)
        assertEquals(listOf("older", "newer"), out.map { it.id })
        val none = ForYouRanker.rank(listOf(older, newer), listOf("s1", "s2"), follows, lists, me = "me", nowSeconds = now)
        assertEquals(listOf("newer", "older"), none.map { it.id })
    }

    @Test
    fun engagementFromOutsideTheNetworkOrFromYouIsIgnored() {
        val network = Popularity.network(setOf(friendA), emptyMap(), me = "me")
        assertFalse("me" in network)
        assertEquals(1, Popularity.engagementPoints(listOf(like(outsider), like("me"), like(friendA)), network))
        assertEquals(0, Popularity.engagementPoints(listOf(like(outsider), like(outsider)), network))
    }

    @Test
    fun eachPersonCountsOncePerKindAndTipsCountMost() {
        val network = setOf(friendA, friendB)
        val list = listOf(like(friendA), like(friendA), like(friendA), Engagement(friendA, EngagementKind.REPOST), Engagement(friendB, EngagementKind.TIP))
        assertEquals(1 + 2 + 3, Popularity.engagementPoints(list, network))
    }

    @Test
    fun outsiderEngagementDoesNotChangeTheOrder() {
        val now = 1_000_000L
        val a = post("a", "s1", (now - 2L * hour).toInt())
        val b = post("b", "s2", (now - 1L * hour).toInt())
        val engagement = mapOf("a" to List(50) { like("x$it".padEnd(64, '0')) })
        val out = ForYouRanker.rank(listOf(a, b), listOf("s1", "s2"), emptySet(), emptyMap(), me = null, engagement = engagement, nowSeconds = now)
        assertEquals(listOf("b", "a"), out.map { it.id })
    }

    @Test
    fun theCapKeepsTheBestThreePerAuthorByScore() {
        val follows = setOf(friendA)
        val now = 1_000_000L
        val posts = (1..5).map { post("p$it", "s", (now - it * 2L * hour).toInt()) }
        val engagement = mapOf("p5" to listOf(like(friendA), like(friendA)), "p4" to listOf(like(friendA)))
        val out = ForYouRanker.rank(posts, listOf("s"), follows, emptyMap(), me = null, engagement = engagement, nowSeconds = now)
        assertEquals(listOf("p4", "p5", "p1"), out.map { it.id })
    }

    @Test
    fun pictureSettingDefaultsToOnAndPolicyRespectsIt() {
        assertTrue(PictureSettings.parse(null))
        assertFalse(PictureSettings.parse(false))
        assertTrue(PicturePolicy.shouldLoad(autoLoad = true, tappedToLoad = false))
        assertFalse(PicturePolicy.shouldLoad(autoLoad = false, tappedToLoad = false))
        assertTrue(PicturePolicy.shouldLoad(autoLoad = false, tappedToLoad = true))
    }

    @Test
    fun declaredPictureLengthOverTenMegabytesIsRefused() {
        assertTrue(PicturePolicy.declaredLengthAllowed(-1))
        assertTrue(PicturePolicy.declaredLengthAllowed(10L * 1024 * 1024))
        assertFalse(PicturePolicy.declaredLengthAllowed(10L * 1024 * 1024 + 1))
    }

    @Test
    fun nearbyOutboxHidesWaitingButKeepsPhotoAndNonNearbyStatus() {
        val pending = FeedDatabase.PendingPublish(
            event = app.kyrn.nostr.NostrEvent(
                id = "a".repeat(64),
                pubkey = "b".repeat(64),
                createdAt = 1_700_000_000,
                kind = 1,
                tags = emptyList(),
                content = "hello"
            ),
            acceptedRelays = emptySet(),
            lastError = null,
            queuedAtMs = 1_700_000_000_000L
        )
        assertEquals(PostStatusKind.WAITING, OutboxStatus.statusFor(pending, isNearby = false))
        assertEquals(PostStatusKind.NONE, OutboxStatus.statusFor(pending, isNearby = true))
        assertEquals(
            PostStatusKind.WAITING_FOR_PHOTO,
            OutboxStatus.statusFor(pending, waitingForPhoto = true, isNearby = true)
        )
    }

    @Test
    fun curatedStreamMergesDedupesAndRanksThroughForYouRanker() {
        val now = 1_000_000L
        val curatedAuthor = "c".repeat(64)
        val authorPost = post("id1", friendA, (now - 3L * hour).toInt())
        val dupCurated = post("ID1", friendA, (now - 3L * hour).toInt())
        val freshCurated = post("id2", curatedAuthor, (now - hour).toInt())

        val merged = ForYouFeed.mergeAndDedupeCandidates(
            authorPosts = listOf(authorPost),
            curatedPosts = listOf(dupCurated, freshCurated)
        )
        assertEquals(listOf("id1", "id2"), merged.map { it.id })

        val filter = FeedNetwork.curatedStreamFilter()
        assertEquals(listOf(app.kyrn.nostr.NostrKind.TEXT_NOTE), filter.kinds)
        assertEquals(FeedNetwork.CURATED_STREAM_LIMIT, filter.limit)
        assertEquals(null, filter.authors)

        val ranked = ForYouRanker.rank(
            posts = merged,
            starterPack = emptyList(),
            follows = setOf(friendA),
            followLists = emptyMap(),
            me = null,
            nowSeconds = now,
            discoveryAuthors = listOf(curatedAuthor)
        )
        assertTrue(ranked.any { it.id == "id2" && it.pubkey == curatedAuthor })
    }
}
