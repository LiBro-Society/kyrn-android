package com.bitchat.android.shell

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.bitchat.android.feed.FeedAccount
import com.bitchat.android.feed.FeedDatabase
import com.bitchat.android.feed.FeedFormat
import com.bitchat.android.feed.FeedKeys
import com.bitchat.android.feed.FeedNetwork
import com.bitchat.android.feed.FeedPost
import com.bitchat.android.feed.ForYouFeed
import com.bitchat.android.feed.ProfileData
import com.bitchat.android.feed.SearchLogic
import com.bitchat.android.gateway.GatewayService
import com.bitchat.android.ui.screens.search.SearchActions
import com.bitchat.android.ui.screens.search.SearchNearbyPerson
import com.bitchat.android.ui.screens.search.SearchPersonRow
import com.bitchat.android.ui.screens.search.SearchPostRow
import com.bitchat.android.ui.screens.search.SearchScreen
import com.bitchat.android.ui.screens.search.SearchSuggestion
import com.bitchat.android.ui.screens.search.SearchUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private fun pictureOf(p: ProfileData?): String? =
    p?.picture?.takeIf { it.startsWith("https://") }

/**
 * Search, live. With an empty field: people nearby (only when someone verified is in range), who to
 * follow (follow-of-follow from For You), topics (most used tags of the starter pack's posts). With text:
 * people, then a hashtag search for `#tag`, then posts. A secret key typed here is cleared with the warning.
 */
@Composable
fun SearchHost() {
    val context = LocalContext.current
    val profiles by FeedNetwork.profiles.collectAsState()
    val feedPosts by FeedNetwork.posts.collectAsState()
    val follows by FeedNetwork.follows.collectAsState()
    val account by FeedAccount.state.collectAsState()
    val suggestionKeys by ForYouFeed.suggestions.collectAsState()
    val ownPub = account.publicKeyHex
    val db = remember(context) { FeedDatabase.getInstance(context) }

    var query by remember { mutableStateOf("") }
    var secretWarning by remember { mutableStateOf<String?>(null) }
    var topics by remember { mutableStateOf<List<String>>(emptyList()) }
    var nearby by remember { mutableStateOf<List<String>>(emptyList()) }
    var dbPosts by remember { mutableStateOf<List<FeedPost>>(emptyList()) }
    var relayHashtagPosts by remember { mutableStateOf<List<FeedPost>>(emptyList()) }
    val online = rememberIsOnline()

    LaunchedEffect(follows) { FeedNetwork.queueProfiles(follows) }
    LaunchedEffect(Unit) {
        ForYouFeed.refresh(context)
        topics = withContext(Dispatchers.IO) {
            val starter = com.bitchat.android.feed.StarterPacks.currentStarterFollows(context)
                .flatMap { FeedNetwork.getPostsByAuthor(context, it) }
            SearchLogic.topTopics(starter)
        }
    }
    LaunchedEffect(query.isBlank()) {
        // Poll while the empty layout is open; the list is empty when nobody verified is in range.
        while (query.isBlank()) {
            nearby = try {
                GatewayService.shared.verifiedNearbyAccountPeers().map { it.nostrPubkeyHex.lowercase() }.distinct()
            } catch (_: Exception) {
                emptyList()
            }
            kotlinx.coroutines.delay(5_000)
        }
    }
    LaunchedEffect(suggestionKeys, nearby) { FeedNetwork.queueProfiles(suggestionKeys + nearby) }
    LaunchedEffect(query, online) {
        val q = query.trim()
        dbPosts = if (q.isEmpty()) emptyList() else withContext(Dispatchers.IO) {
            try { db.searchPosts(if (SearchLogic.isHashtagQuery(q)) "#" + SearchLogic.hashtagOf(q) else q, 60) } catch (_: Exception) { emptyList() }
        }
        // Debounced relay hashtag search when online.
        if (online && SearchLogic.isHashtagQuery(q)) {
            val tag = SearchLogic.hashtagOf(q)
            if (tag.length >= 2) {
                kotlinx.coroutines.delay(350L)
                relayHashtagPosts = FeedNetwork.fetchPostsByHashtag(context, tag)
            } else {
                relayHashtagPosts = emptyList()
            }
        } else {
            relayHashtagPosts = emptyList()
        }
    }

    val trimmed = query.trim()
    val now = System.currentTimeMillis() / 1000
    fun nameOf(pub: String) = profiles[pub]?.shownName ?: FeedKeys.shortNpub(pub)

    val parsedKey = remember(trimmed, ownPub) {
        (FeedKeys.parsePublicKey(trimmed, ownPub) as? FeedKeys.PublicParseResult.Ok)?.publicKeyHex
    }
    // Resolve profile metadata when the user pastes an npub.
    LaunchedEffect(parsedKey) { parsedKey?.let { FeedNetwork.queueProfile(it) } }
    val peopleKeys = remember(trimmed, profiles, parsedKey) {
        (listOfNotNull(parsedKey) + SearchLogic.matchPeople(trimmed, profiles)).distinct()
    }
    val deletedIds by FeedNetwork.deletedPostIds.collectAsState()
    val postRows = remember(trimmed, feedPosts, dbPosts, relayHashtagPosts, profiles, deletedIds) {
        val visiblePosts = (feedPosts + dbPosts + relayHashtagPosts)
            .distinctBy { it.id }
            .filterNot { it.id.trim().lowercase() in deletedIds }
        SearchLogic.matchPosts(trimmed, visiblePosts).map { p ->
            SearchPostRow(
                id = p.id,
                name = nameOf(p.pubkey),
                handle = com.bitchat.android.feed.ui.PostMapping.handleFor(profiles[p.pubkey], p.pubkey),
                time = FeedFormat.age(now, p.createdAt.toLong()),
                text = p.text
            )
        }
    }

    Column(Modifier.fillMaxSize().statusBarsPadding().imePadding()) {
        SearchScreen(
            state = SearchUiState(
                query = query,
                secretKeyWarning = secretWarning,
                nearbyPeople = nearby.take(12).map {
                    SearchNearbyPerson(it, nameOf(it), nameOf(it).substringBefore(' '), pictureOf(profiles[it]))
                },
                suggestions = suggestionKeys.map {
                    SearchSuggestion(
                        pubkey = it,
                        name = nameOf(it),
                        bio = profiles[it]?.about?.take(100).orEmpty(),
                        following = it in follows,
                        avatarUrl = pictureOf(profiles[it])
                    )
                },
                topics = topics,
                people = peopleKeys.map {
                    SearchPersonRow(
                        it,
                        nameOf(it),
                        com.bitchat.android.feed.ui.PostMapping.handleFor(profiles[it], it),
                        pictureOf(profiles[it])
                    )
                },
                posts = postRows
            ),
            on = SearchActions(
                onQueryChange = {
                    val (safe, warn) = FeedKeys.guardPublicInput(it, ownPub)
                    query = safe
                    secretWarning = warn
                },
                onClear = { query = ""; secretWarning = null },
                onOpenPerson = { openAuthor(it, ownPub?.lowercase()) },
                onFollow = { FeedNetwork.toggleFollow(context, it) },
                onTopic = { query = it },
                onOpenPost = { ShellNavigator.openThread(it) }
            )
        )
    }
}
