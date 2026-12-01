package com.bitchat.android.feed.ui

import com.bitchat.android.feed.FeedDatabase
import com.bitchat.android.feed.FeedPost
import com.bitchat.android.feed.PostStatusKind
import com.bitchat.android.ui.screens.post.PostStatus
import com.bitchat.android.ui.screens.post.TipState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PostMappingTest {
    private val me = "a".repeat(64)
    private val other = "b".repeat(64)

    private fun map(
        post: FeedPost,
        stats: FeedDatabase.PostStats = FeedDatabase.PostStats(),
        imeta: List<List<String>> = emptyList(),
        hidden: Boolean = false
    ) = PostMapping.toUi(post, null, stats, me, nowSeconds = 1_000_000L, imeta = imeta, picturesHiddenByUser = hidden, pending = null)

    @Test
    fun countsAreCompact() {
        assertEquals("0", PostMapping.compactCount(0))
        assertEquals("999", PostMapping.compactCount(999))
        assertEquals("1K", PostMapping.compactCount(1_000))
        assertEquals("1.2K", PostMapping.compactCount(1_234))
        assertEquals("15K", PostMapping.compactCount(15_300))
        assertEquals("2.5M", PostMapping.compactCount(2_500_000))
    }

    @Test
    fun durationReadsLikeAPlayer() {
        assertEquals("0:10", PostMapping.duration(10))
        assertEquals("1:05", PostMapping.duration(65))
        assertEquals("1:02:03", PostMapping.duration(3723))
        assertNull(PostMapping.duration(null))
    }

    @Test
    fun statusKindsMapToTheLayoutStatus() {
        assertNull(PostMapping.status(PostStatusKind.NONE))
        assertEquals(PostStatus.WaitingToSend, PostMapping.status(PostStatusKind.WAITING))
        assertEquals(PostStatus.SentViaNearby, PostMapping.status(PostStatusKind.VIA_NEARBY))
        assertEquals(PostStatus.WaitingToUploadPhoto, PostMapping.status(PostStatusKind.WAITING_FOR_PHOTO))
    }

    @Test
    fun ownPostsGetOwnTipStateAndOthersAreReady() {
        assertEquals(TipState.Own, map(FeedPost("1", me, 10, "hi")).tipState)
        assertEquals(TipState.Ready, map(FeedPost("2", other, 10, "hi")).tipState)
    }

    @Test
    fun picturesComeOutOfTheTextAndAreHiddenWhenTheSettingSaysSo() {
        val ui = map(FeedPost("1", other, 10, "look https://x.org/a.jpg"), hidden = true)
        assertEquals("look", ui.text)
        assertEquals(listOf("https://x.org/a.jpg"), ui.pictures)
        assertTrue(ui.picturesHidden)
        assertFalse(map(FeedPost("2", other, 10, "no picture"), hidden = true).picturesHidden)
    }

    @Test
    fun tipTotalShowsVerifiedAmountOnly() {
        val ui = map(FeedPost("1", other, 10, "x"), stats = FeedDatabase.PostStats(tipCount = 2, tipTotalSompi = 1_400_000_000L))
        assertEquals("14", ui.tipCount)
    }

    @Test
    fun othersPostsNeverShowAStatusLine() {
        val pending = null
        val ui = PostMapping.toUi(FeedPost("1", other, 10, "x"), null, FeedDatabase.PostStats(), me, 20L, emptyList(), false, pending)
        assertNull(ui.status)
    }

    @Test
    fun readableHandleAndNoDuplicateNpub() {
        val withHandle = com.bitchat.android.feed.ProfileMetadata.parse("""{"name":"maya","display_name":"Maya Okafor"}""")
        val ui1 = PostMapping.toUi(FeedPost("1", other, 10, "hi"), withHandle, FeedDatabase.PostStats(), me, 20L, emptyList(), false, null)
        assertEquals("Maya Okafor", ui1.name)
        assertEquals("@maya", ui1.handle)

        val multiWord = com.bitchat.android.feed.ProfileMetadata.parse("""{"name":"AP News"}""")
        val ui2 = PostMapping.toUi(FeedPost("2", other, 10, "hi"), multiWord, FeedDatabase.PostStats(), me, 20L, emptyList(), false, null)
        assertEquals("AP News", ui2.name)
        assertEquals(com.bitchat.android.feed.FeedKeys.shortNpub(other), ui2.handle)

        val uiMissing = PostMapping.toUi(FeedPost("3", other, 10, "hi"), null, FeedDatabase.PostStats(), me, 20L, emptyList(), false, null)
        assertEquals(com.bitchat.android.feed.FeedKeys.shortNpub(other), uiMissing.name)
        assertEquals("", uiMissing.handle)
    }

    @Test
    fun videoMappingCarriesVideoUrlAlongsidePosterAndDuration() {
        val plain = map(FeedPost("v1", other, 10, "watch https://cdn.example/clip.mp4"))
        assertEquals("https://cdn.example/clip.mp4", plain.video?.videoUrl)
        assertNull(plain.video?.thumbnailUrl)
        assertNull(plain.video?.duration)

        val imeta = listOf(listOf("imeta", "url https://cdn.example/clip.mp4", "m video/mp4", "image https://cdn.example/poster.jpg", "duration 42"))
        val tagged = map(FeedPost("v2", other, 10, "watch"), imeta = imeta)
        assertEquals("https://cdn.example/clip.mp4", tagged.video?.videoUrl)
        assertEquals("https://cdn.example/poster.jpg", tagged.video?.thumbnailUrl)
        assertEquals("0:42", tagged.video?.duration)
    }

    @Test
    fun nostrToUiCarriesNearbyBadgeFlagWithoutDisablingNostrActions() {
        val normal = map(FeedPost("n1", other, 10, "regular"))
        assertFalse(normal.isNearby)
        assertFalse(normal.isNearbyOnly)
        assertTrue(normal.canOpenAuthor)
        assertFalse(normal.canDeleteNearby)

        val mergedNearby = PostMapping.toUi(
            post = FeedPost("n2", other, 10, "heard nearby too"),
            profile = null,
            stats = FeedDatabase.PostStats(),
            me = me,
            nowSeconds = 1_000_000L,
            imeta = emptyList(),
            picturesHiddenByUser = false,
            pending = null,
            isNearby = true
        )
        assertTrue(mergedNearby.isNearby)
        assertFalse(mergedNearby.isNearbyOnly)
        assertTrue(mergedNearby.canOpenAuthor)
        assertFalse(mergedNearby.canDeleteNearby)
    }

    @Test
    fun nearbyItemsShowAgeAndPreferProfileHandleOverShortNpub() {
        val singleDisplayOnly = com.bitchat.android.feed.ProfileMetadata.parse("""{"display_name":"Sora"}""")!!
        val uiSigned = PostMapping.toUi(
            post = FeedPost("n_sora", other, 999_880, "hello"),
            profile = singleDisplayOnly,
            stats = FeedDatabase.PostStats(),
            me = me,
            nowSeconds = 1_000_000L,
            imeta = emptyList(),
            picturesHiddenByUser = false,
            pending = null,
            isNearby = true
        )
        assertEquals("Sora", uiSigned.name)
        assertEquals("@Sora", uiSigned.handle)
        assertEquals("2m", uiSigned.time)
        assertTrue(uiSigned.isNearby)
        assertFalse(uiSigned.isNearbyOnly)

        val knownBoard = com.bitchat.android.board.BoardItem(
            id = "b:sora",
            source = com.bitchat.android.board.BoardSource.BOARD,
            senderPeer = "peer1",
            accountKey = other,
            nickname = "anon1234",
            text = "board hello",
            timeMs = 999_880_000L,
            isOwn = false
        )
        val uiBoardKnown = PostMapping.nearbyToUi(
            item = knownBoard,
            profiles = mapOf(other.uppercase() to singleDisplayOnly),
            ownProfile = null,
            me = me,
            nowSeconds = 1_000_000L
        )
        assertEquals("Sora", uiBoardKnown.name)
        assertEquals("@Sora", uiBoardKnown.handle)
        assertEquals("2m", uiBoardKnown.time)
        assertTrue(uiBoardKnown.isNearby)
        assertTrue(uiBoardKnown.isNearbyOnly)

        val unboundBoard = knownBoard.copy(id = "b:unbound", accountKey = null, nickname = "Sam")
        val uiBoardUnbound = PostMapping.nearbyToUi(
            item = unboundBoard,
            profiles = emptyMap(),
            ownProfile = null,
            me = me,
            nowSeconds = 1_000_000L
        )
        assertEquals("Sam", uiBoardUnbound.name)
        assertEquals("", uiBoardUnbound.handle)
        assertEquals("2m", uiBoardUnbound.time)
        assertTrue(uiBoardUnbound.isNearby)
        assertTrue(uiBoardUnbound.isNearbyOnly)
        assertFalse(uiBoardUnbound.canOpenAuthor)
    }

    @Test
    fun formatsNostrMentionsAndMapsDepthOneQuotedPostCard() {
        val quotedId = "33".repeat(32)
        val nestedId = "44".repeat(32)
        val noteUri = "nostr:${com.bitchat.android.feed.FeedKeys.noteIdOf(quotedId)}"
        val nestedUri = "nostr:${com.bitchat.android.feed.FeedKeys.noteIdOf(nestedId)}"
        val mentionUri = "nostr:${com.bitchat.android.feed.FeedKeys.npubOf(other)}"
        val maya = com.bitchat.android.feed.ProfileMetadata.parse("""{"name":"maya","display_name":"Maya Okafor"}""")!!
        val profiles = mapOf(other to maya)

        val quotedPost = FeedPost(
            id = quotedId,
            pubkey = other,
            createdAt = 999_700,
            text = "Original note with photo https://cdn.example/q.jpg and nested $nestedUri"
        )
        val nestedPost = FeedPost(
            id = nestedId,
            pubkey = me,
            createdAt = 999_600,
            text = "Should never recurse"
        )
        val outerPost = FeedPost(
            id = "55".repeat(32),
            pubkey = me,
            createdAt = 999_900,
            text = "Shoutout $mentionUri\n$noteUri"
        )

        // Without quoted post resolved yet: mention formats, quote URI stays intact, quotedPost is null
        val unresolved = PostMapping.toUi(
            post = outerPost,
            profile = null,
            stats = FeedDatabase.PostStats(),
            me = me,
            nowSeconds = 1_000_000L,
            imeta = emptyList(),
            picturesHiddenByUser = false,
            pending = null,
            quotedPosts = emptyMap(),
            profiles = profiles
        )
        assertNull(unresolved.quotedPost)
        assertEquals("Shoutout @maya\n$noteUri", unresolved.text)

        // With quoted post resolved: URI stripped, QuotedPostUi populated (depth 1 only)
        val resolved = PostMapping.toUi(
            post = outerPost,
            profile = null,
            stats = FeedDatabase.PostStats(),
            me = me,
            nowSeconds = 1_000_000L,
            imeta = emptyList(),
            picturesHiddenByUser = false,
            pending = null,
            quotedPosts = mapOf(quotedId to quotedPost, nestedId to nestedPost),
            profiles = profiles
        )
        assertEquals("Shoutout @maya", resolved.text)
        val card = resolved.quotedPost!!
        assertEquals(quotedId, card.id)
        assertEquals("Maya Okafor", card.name)
        assertEquals("@maya", card.handle)
        assertEquals("5m", card.time)
        assertEquals("https://cdn.example/q.jpg", card.pictureUrl)
        assertTrue(card.text.contains("Original note with photo"))
        assertTrue(card.text.contains(nestedUri))
    }

    @Test
    fun qTagQuoteMapsWithoutInlineUriAndSelfQuoteIsIgnored() {
        val quotedId = "66".repeat(32)
        val outerId = "77".repeat(32)
        val quotedPost = FeedPost(quotedId, other, 999_800, "Quoted via q tag")
        val outerPost = FeedPost(outerId, me, 999_900, "My commentary")

        val mapped = PostMapping.toUi(
            post = outerPost,
            profile = null,
            stats = FeedDatabase.PostStats(),
            me = me,
            nowSeconds = 1_000_000L,
            imeta = emptyList(),
            picturesHiddenByUser = false,
            pending = null,
            quotedPosts = mapOf(quotedId to quotedPost),
            quotedEventId = quotedId
        )
        assertEquals("My commentary", mapped.text)
        assertEquals(quotedId, mapped.quotedPost?.id)
        assertEquals("Quoted via q tag", mapped.quotedPost?.text)

        val selfQuote = PostMapping.toUi(
            post = outerPost,
            profile = null,
            stats = FeedDatabase.PostStats(),
            me = me,
            nowSeconds = 1_000_000L,
            imeta = emptyList(),
            picturesHiddenByUser = false,
            pending = null,
            quotedPosts = mapOf(outerId to outerPost),
            quotedEventId = outerId
        )
        assertNull(selfQuote.quotedPost)
    }

    @Test
    fun ownNostrPostsAreDeletableWithoutEnablingNearbyDelete() {
        val own = map(FeedPost("own1", me.uppercase(), 10, "my post"))
        assertTrue(own.canDelete)
        assertFalse(own.canDeleteNearby)

        val others = map(FeedPost("other1", other, 10, "their post"))
        assertFalse(others.canDelete)
        assertFalse(others.canDeleteNearby)

        val ownRepostOfOther = map(FeedPost("repost1", other, 10, "their post", repostedByPubkey = me, repostedAt = 12))
        assertFalse(ownRepostOfOther.canDelete)
        assertFalse(ownRepostOfOther.canDeleteNearby)
    }
}
