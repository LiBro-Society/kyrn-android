package com.bitchat.android.feed.ui

import com.bitchat.android.board.BoardItem
import com.bitchat.android.board.BoardSource
import com.bitchat.android.feed.FeedDatabase
import com.bitchat.android.feed.FeedFormat
import com.bitchat.android.feed.FeedKeys
import com.bitchat.android.feed.FeedPost
import com.bitchat.android.feed.HomeFeedMerge
import com.bitchat.android.feed.NostrEntityLinks
import com.bitchat.android.feed.OutboxStatus
import com.bitchat.android.feed.PostStatusKind
import com.bitchat.android.feed.ProfileData
import com.bitchat.android.feed.TipTotals
import com.bitchat.android.feed.media.NoteMediaExtractor
import com.bitchat.android.ui.screens.post.PostStatus
import com.bitchat.android.ui.screens.post.PostUi
import com.bitchat.android.ui.screens.post.QuotedPostUi
import com.bitchat.android.ui.screens.post.TipState
import com.bitchat.android.ui.screens.post.VideoUi

/** Turns feed data into the display values the screen layouts want. Pure: no I/O. */
object PostMapping {
    private val ANON_NICK = Regex("^anon[0-9a-fA-F]{4,}$", RegexOption.IGNORE_CASE)
    /** 0..999 as is, then "1.2K", "15K", "1.2M". */
    fun compactCount(n: Int): String = when {
        n < 1_000 -> n.coerceAtLeast(0).toString()
        n < 10_000 -> trimZero(n / 1_000.0) + "K"
        n < 1_000_000 -> (n / 1_000).toString() + "K"
        else -> trimZero(n / 1_000_000.0) + "M"
    }

    private fun trimZero(v: Double): String {
        val t = String.format(java.util.Locale.US, "%.1f", Math.floor(v * 10) / 10)
        return t.removeSuffix(".0")
    }

    /** "0:10", "1:05", "1:02:03". */
    fun duration(seconds: Int?): String? {
        if (seconds == null || seconds < 0) return null
        val h = seconds / 3600
        val m = (seconds % 3600) / 60
        val s = seconds % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }

    fun status(kind: PostStatusKind): PostStatus? = when (kind) {
        PostStatusKind.NONE -> null
        PostStatusKind.WAITING -> PostStatus.WaitingToSend
        PostStatusKind.VIA_NEARBY -> PostStatus.SentViaNearby
        PostStatusKind.WAITING_FOR_PHOTO -> PostStatus.WaitingToUploadPhoto
    }

    /** The tip button here only shows states: your own posts are [TipState.Own], everything else is ready. */
    fun tipState(isOwn: Boolean): TipState = if (isOwn) TipState.Own else TipState.Ready

    /**
     * Handle to display next to a name: `@name` when the profile has a single-token name,
     * otherwise a short `npub1…` (or blank when [suppressDuplicateNpub] is true and the name
     * itself is already falling back to `shortNpub`).
     */
    fun handleFor(profile: ProfileData?, pubkeyHex: String, suppressDuplicateNpub: Boolean = false): String {
        profile?.shownHandle?.let { return it }
        if (suppressDuplicateNpub && profile?.shownName == null) return ""
        return FeedKeys.shortNpub(pubkeyHex)
    }

    fun toUi(
        post: FeedPost,
        profile: ProfileData?,
        stats: FeedDatabase.PostStats,
        me: String?,
        nowSeconds: Long,
        imeta: List<List<String>>,
        picturesHiddenByUser: Boolean,
        pending: FeedDatabase.PendingPublish?,
        tipStateOverride: TipState? = null,
        tipAmountLabel: String = "1",
        repostedByName: String? = null,
        isNearby: Boolean = false,
        quotedPosts: Map<String, FeedPost> = emptyMap(),
        profiles: Map<String, ProfileData> = emptyMap(),
        quotedEventId: String? = null,
        quotedImeta: List<List<String>> = emptyList()
    ): PostUi {
        val media = NoteMediaExtractor.extract(post.text, imeta)
        val isOwn = me != null && post.pubkey.equals(me, ignoreCase = true)
        val name = profile?.shownName ?: FeedKeys.shortNpub(post.pubkey)
        val resolvedQuoteId = quotedEventId?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            ?: NostrEntityLinks.extractQuotedEventId(post.text, imeta)
        val effectiveQuoteId = resolvedQuoteId?.takeIf { !it.equals(post.id, ignoreCase = true) }
        val quotedFeedPost = effectiveQuoteId?.let { id ->
            quotedPosts[id] ?: quotedPosts.entries.firstOrNull { it.key.equals(id, ignoreCase = true) }?.value
        }
        val quotedPostUi = quotedFeedPost?.let { qp ->
            val qPubLower = qp.pubkey.lowercase()
            val qProfile = profiles[qPubLower]
                ?: profiles.entries.firstOrNull { it.key.equals(qp.pubkey, ignoreCase = true) }?.value
            val qMedia = NoteMediaExtractor.extract(qp.text, quotedImeta)
            val qText = NostrEntityLinks.formatText(qMedia.text, profiles)
            QuotedPostUi(
                id = qp.id,
                pubkey = qp.pubkey,
                name = qProfile?.shownName ?: FeedKeys.shortNpub(qp.pubkey),
                handle = handleFor(qProfile, qp.pubkey, suppressDuplicateNpub = true),
                time = FeedFormat.age(nowSeconds, qp.createdAt.toLong()),
                text = qText,
                avatarUrl = httpsUrlOrNull(qProfile?.picture),
                pictureUrl = qMedia.pictures.firstOrNull()?.url,
                picturesHidden = picturesHiddenByUser && qMedia.pictures.isNotEmpty(),
                video = qMedia.video?.let { VideoUi(it.posterUrl, duration(it.durationSeconds), it.url) }
            )
        }
        val displayText = NostrEntityLinks.formatText(
            text = media.text,
            profiles = profiles,
            stripQuotedEventId = if (quotedPostUi != null) effectiveQuoteId else null
        )
        return PostUi(
            id = post.id,
            pubkey = post.pubkey,
            name = name,
            handle = handleFor(profile, post.pubkey, suppressDuplicateNpub = true),
            time = FeedFormat.age(nowSeconds, post.createdAt.toLong()),
            text = displayText,
            avatarUrl = httpsUrlOrNull(profile?.picture),
            pictures = media.pictures.map { it.url },
            picturesHidden = picturesHiddenByUser && media.pictures.isNotEmpty(),
            video = media.video?.let { VideoUi(it.posterUrl, duration(it.durationSeconds), it.url) },
            status = if (isOwn) status(OutboxStatus.statusFor(pending)) else null,
            replies = compactCount(stats.replyCount),
            reposts = compactCount(stats.repostCount),
            reposted = stats.repostedByMe,
            likes = compactCount(stats.likeCount),
            liked = stats.likedByMe,
            tipCount = TipTotals.text(stats.tipTotalSompi),
            tipState = tipStateOverride ?: tipState(isOwn),
            tipAmount = tipAmountLabel,
            repostedBy = repostedByName,
            isNearby = isNearby,
            canDelete = isOwn,
            quotedPost = quotedPostUi
        )
    }

    /**
     * Maps a nearby-only [BoardItem] (no matching Nostr event yet) into a [PostUi] card.
     * Own posts resolve from [ownProfile] -> [profiles] -> non-anon nickname -> short npub.
     * Bound peers resolve from [profiles] -> non-anon nickname -> short npub; mesh-only peers
     * show their nickname and disable profile/Nostr actions.
     */
    fun nearbyToUi(
        item: BoardItem,
        profiles: Map<String, ProfileData>,
        ownProfile: ProfileData?,
        me: String?,
        nowSeconds: Long
    ): PostUi {
        val accountKey = HomeFeedMerge.resolvedAccountKey(item, me)
        val validAccountKey = accountKey?.takeIf { HomeFeedMerge.isAccountKey(it) }
        val mapProfile = accountKey?.let { key ->
            profiles[key] ?: profiles.entries.firstOrNull { it.key.equals(key, ignoreCase = true) }?.value
        }
        val profile = if (item.isOwn) {
            ownProfile?.takeIf { it.shownName != null || it.shownHandle != null || it.picture != null }
                ?: mapProfile
                ?: ownProfile
        } else {
            mapProfile
        }
        val fallbackNick = item.nickname.trim()
        val nonAnonNick = fallbackNick.takeIf { it.isNotEmpty() && !ANON_NICK.matches(it) }
        val name = profile?.shownName
            ?: if (validAccountKey != null) {
                nonAnonNick ?: FeedKeys.shortNpub(validAccountKey)
            } else if (item.isOwn) {
                nonAnonNick ?: accountKey?.take(12) ?: item.senderPeer?.take(8) ?: ""
            } else {
                fallbackNick.ifEmpty { item.senderPeer?.take(8) ?: "" }
            }
        val handle = if (validAccountKey != null) {
            handleFor(profile, validAccountKey, suppressDuplicateNpub = true)
        } else {
            ""
        }
        val avatarKey = validAccountKey ?: accountKey ?: item.senderPeer ?: item.id
        return PostUi(
            id = item.id,
            pubkey = avatarKey,
            name = name,
            handle = handle,
            time = FeedFormat.age(nowSeconds, item.timeMs / 1000L),
            text = NostrEntityLinks.formatText(item.text.trim(), profiles),
            avatarUrl = httpsUrlOrNull(profile?.picture),
            tipState = TipState.Own,
            isNearby = true,
            isNearbyOnly = true,
            canOpenAuthor = validAccountKey != null,
            canDeleteNearby = item.isOwn && item.source == BoardSource.BOARD
        )
    }

    /** Enforces HTTPS-only remote media URLs across all hosts. */
    fun httpsUrlOrNull(raw: String?): String? =
        raw?.trim()?.takeIf { it.startsWith("https://", ignoreCase = true) }
}
