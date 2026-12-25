package app.kyrn.feed

import app.kyrn.shell.ProfileLogic
import app.kyrn.ui.screens.profile.ProfileTab
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private fun key(i: Int): String = i.toString(16).padStart(64, '0')

private fun post(
    id: String,
    pubkey: String,
    createdAt: Int,
    replyTo: String? = null,
    repostedBy: String? = null,
    repostedAt: Int? = null
): FeedPost = FeedPost(
    id = id,
    pubkey = pubkey,
    createdAt = createdAt,
    text = "t",
    replyToId = replyTo,
    repostedByPubkey = repostedBy,
    repostedAt = repostedAt
)

private fun weights(): Map<String, Int> =
    (1..20).associate { key(it) to (if (it == 10) 91 else 100 - it) }

private fun pack5(): List<String> = (101..105).map { key(it) }

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class FeedC2LogicTest {
    @Test
    fun homeAuthorBatches_ownKeyFirst_thenFollows_lowercasedDeduplicatedInvalidDropped() {
        val own = key(0xAA).uppercase()
        val follows = listOf(
            key(1),
            key(2),
            key(1),
            "not-a-key",
            key(0xAB).uppercase(),
            "  ${key(4)} "
        )
        val result = FeedNetwork.homeAuthorBatches(follows, own)
        assertEquals(
            listOf(listOf(key(0xAA), key(1), key(2), key(0xAB), key(4))),
            result
        )
    }

    @Test
    fun homeAuthorBatches_450FollowsPlusOwn_splitIntoSizes200_200_51() {
        val own = key(100000)
        val follows = (1..450).map { key(it) }
        val batches = FeedNetwork.homeAuthorBatches(follows, own)
        assertEquals(listOf(200, 200, 51), batches.map { it.size })
        val all = batches.flatten()
        assertEquals(451, all.size)
        assertEquals(451, all.toSet().size)
        assertEquals(own, all.first())
        assertTrue(all.contains(key(450)))
    }

    @Test
    fun homeAuthorBatches_moreThan1000Authors_capsAt1000_ownKeyStillFirst() {
        val own = key(0x5000)
        val follows = (1..1200).map { key(it) }
        val all = FeedNetwork.homeAuthorBatches(follows, own).flatten()
        assertEquals(1000, all.size)
        assertEquals(own, all.first())
    }

    @Test
    fun homeAuthorBatches_noFollowsAndNullOwn_isEmpty() {
        val result = FeedNetwork.homeAuthorBatches(emptyList(), null)
        assertTrue(result.isEmpty())
    }

    @Test
    fun homeRequestLimit_50OrMoreFollows_is150() {
        assertEquals(150, FeedNetwork.homeRequestLimit(50))
        assertEquals(150, FeedNetwork.homeRequestLimit(500))
    }

    @Test
    fun homeRequestLimit_fewerThan50Follows_is100() {
        assertEquals(100, FeedNetwork.homeRequestLimit(0))
        assertEquals(100, FeedNetwork.homeRequestLimit(49))
    }

    @Test
    fun pickFetchAuthors_twelveTotal_topNineThenThreePackCreators() {
        val result = ForYouFeed.pickFetchAuthors(weights(), pack5(), null, total = 12)
        val expected = (1..9).map { key(it) } + listOf(key(101), key(102), key(103))
        assertEquals(expected, result)
    }

    @Test
    fun pickFetchAuthors_packCreatorsAlreadyInTop_areSkipped() {
        val pack = listOf(key(2), key(101), key(3), key(102), key(104))
        val result = ForYouFeed.pickFetchAuthors(weights(), pack, null, total = 12)
        assertEquals(12, result.size)
        assertEquals(listOf(key(101), key(102), key(104)), result.takeLast(3))
    }

    @Test
    fun pickFetchAuthors_rotationChangesWhichPackCreatorsArePicked() {
        val atZero = ForYouFeed.pickFetchAuthors(weights(), pack5(), null, rotation = 0, total = 12)
        val atTwo = ForYouFeed.pickFetchAuthors(weights(), pack5(), null, rotation = 2, total = 12)
        assertEquals(listOf(key(101), key(102), key(103)), atZero.takeLast(3))
        assertEquals(listOf(key(103), key(104), key(105)), atTwo.takeLast(3))
    }

    @Test
    fun pickFetchAuthors_negativeRotation_picksPackWithoutException() {
        val result = ForYouFeed.pickFetchAuthors(weights(), pack5(), null, rotation = -1, total = 12)
        assertEquals(12, result.size)
        assertEquals(listOf(key(105), key(101), key(102)), result.takeLast(3))
    }

    @Test
    fun pickFetchAuthors_emptyPack_fillsWithBestWeighted() {
        val result = ForYouFeed.pickFetchAuthors(weights(), emptyList(), null, total = 12)
        assertEquals((1..12).map { key(it) }, result)
    }

    @Test
    fun pickFetchAuthors_fewerWeightedThanTotal_noPaddingNoDuplicates() {
        val small = (1..5).associate { key(it) to (10 - it) }
        val result = ForYouFeed.pickFetchAuthors(small, emptyList(), null, total = 12)
        assertEquals((1..5).map { key(it) }, result)
        assertEquals(result.size, result.toSet().size)
    }

    @Test
    fun pickFetchAuthors_ownKeyNeverReturned() {
        val me = key(0xAA)
        val withMe = weights() + (me to 1000)
        val pack = listOf(me) + pack5()
        val result = ForYouFeed.pickFetchAuthors(withMe, pack, me.uppercase(), total = 12)
        assertEquals(12, result.size)
        assertFalse(result.contains(me))
    }

    @Test
    fun pickFetchAuthors_totalZero_isEmpty() {
        val result = ForYouFeed.pickFetchAuthors(weights(), pack5(), null, total = 0)
        assertTrue(result.isEmpty())
    }

    @Test
    fun mergeProfilePosts_combinesOwnAndReposts_newestFirstBySortTime() {
        val a = key(0xA1)
        val b = key(0xB2)
        val c = key(0xC3)
        val own = listOf(post("n1", a, 1500), post("n0", a, 1000))
        val reposts = listOf(post("old", b, 100, repostedBy = c, repostedAt = 2000))
        val result = FeedNetwork.mergeProfilePosts(own, reposts, emptySet())
        assertEquals(listOf("old", "n1", "n0"), result.map { it.id })
    }

    @Test
    fun mergeProfilePosts_sameIdAsNoteAndRepost_appearsOnceNewerWins() {
        val a = key(0xA1)
        val c = key(0xC3)
        val own = listOf(post("dup", a, 1000))
        val reposts = listOf(post("dup", a, 1000, repostedBy = c, repostedAt = 3000))
        val result = FeedNetwork.mergeProfilePosts(own, reposts, emptySet())
        assertEquals(1, result.size)
        assertEquals(c, result[0].repostedByPubkey)
        assertEquals(3000, result[0].repostedAt)
    }

    @Test
    fun mergeProfilePosts_deletedIdsRemoved_evenWhenPostIdUpperCase() {
        val a = key(0xA1)
        val own = listOf(post("AB12", a, 1000), post("keep", a, 900))
        val result = FeedNetwork.mergeProfilePosts(own, emptyList(), setOf("ab12"))
        assertEquals(listOf("keep"), result.map { it.id })
    }

    @Test
    fun ProfileLogic_postsTab_includesRepostsAndOwnNotes_sortedBySortTime() {
        val me = key(0xA1)
        val other = key(0xB2)
        val posts = listOf(
            post("n", me, 1000),
            post("r", me, 1200, replyTo = "p0"),
            post("rp", other, 500, repostedBy = me, repostedAt = 2000),
            post("n2", me, 1500)
        )
        val result = ProfileLogic.itemsFor(ProfileTab.Posts, posts) { false }
        assertEquals(listOf("rp", "n2", "n"), result.map { it.id })
    }

    @Test
    fun ProfileLogic_repliesTab_excludesReposts() {
        val me = key(0xA1)
        val other = key(0xB2)
        val posts = listOf(
            post("r", me, 1200, replyTo = "p0"),
            post("rr", other, 500, replyTo = "p0", repostedBy = me, repostedAt = 2000),
            post("n", me, 1000)
        )
        val result = ProfileLogic.itemsFor(ProfileTab.Replies, posts) { false }
        assertEquals(listOf("r"), result.map { it.id })
    }

    @Test
    fun ProfileLogic_mediaTab_excludesRepostsEvenWhenHasMedia() {
        val me = key(0xA1)
        val other = key(0xB2)
        val posts = listOf(
            post("n", me, 1000),
            post("n2", me, 1500),
            post("rp", other, 500, repostedBy = me, repostedAt = 2000)
        )
        val result = ProfileLogic.itemsFor(ProfileTab.Media, posts) { true }
        assertEquals(listOf("n2", "n"), result.map { it.id })
    }

    @Test
    fun ProfileLogic_postCount_countsOwnNonReplyNotesOnly() {
        val me = key(0xA1)
        val other = key(0xB2)
        val posts = listOf(
            post("n", me, 1000),
            post("r", me, 1200, replyTo = "p0"),
            post("rp", other, 500, repostedBy = me, repostedAt = 2000),
            post("n2", me, 1500)
        )
        assertEquals(2, ProfileLogic.postCount(posts))
    }

    @Test
    fun ProfileMetadata_proxySourceOf_atproto_isBluesky() {
        val tags = listOf(listOf("proxy", "at://did:plc:x/app.bsky.feed.post/1", "atproto"))
        assertEquals(ProxySource.BLUESKY, ProfileMetadata.proxySourceOf(tags))
    }

    @Test
    fun ProfileMetadata_proxySourceOf_activitypub_isMastodon() {
        val tags = listOf(listOf("proxy", "https://mastodon.example/@a", "activitypub"))
        assertEquals(ProxySource.MASTODON, ProfileMetadata.proxySourceOf(tags))
    }

    @Test
    fun ProfileMetadata_proxySourceOf_unknownProtocol_isNull() {
        val tags = listOf(listOf("proxy", "https://example.org/x", "rss"))
        assertNull(ProfileMetadata.proxySourceOf(tags))
    }

    @Test
    fun ProfileMetadata_proxySourceOf_tagWithOnlyTwoItems_isNull() {
        val tags = listOf(listOf("proxy", "https://mastodon.example/@a"))
        assertNull(ProfileMetadata.proxySourceOf(tags))
    }

    @Test
    fun ProfileMetadata_parse_setsHasProxyTagAndProxySource() {
        val tags = listOf(listOf("proxy", "at://did:plc:x/app.bsky.feed.post/1", "atproto"))
        val profile = ProfileMetadata.parse("{\"name\":\"a\"}", tags)
        assertNotNull(profile)
        assertTrue(profile?.hasProxyTag == true)
        assertEquals(ProxySource.BLUESKY, profile?.proxySource)
    }
}
