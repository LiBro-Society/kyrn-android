package app.kyrn.shell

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
import app.kyrn.feed.FeedAccount
import app.kyrn.feed.FeedDatabase
import app.kyrn.feed.FeedFormat
import app.kyrn.feed.FeedKeys
import app.kyrn.feed.FeedNetwork
import app.kyrn.feed.FeedPost
import app.kyrn.feed.ForYouFeed
import app.kyrn.feed.ProfileData
import app.kyrn.feed.SearchLogic
import app.kyrn.gateway.GatewayService
import app.kyrn.ui.screens.search.SearchActions
import app.kyrn.ui.screens.search.SearchNearbyPerson
import app.kyrn.ui.screens.search.SearchPersonRow
import app.kyrn.ui.screens.search.SearchPostRow
import app.kyrn.ui.screens.search.SearchScreen
import app.kyrn.ui.screens.search.SearchSuggestion
import app.kyrn.ui.screens.search.SearchUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import app.kyrn.feed.StarterPacks
import app.kyrn.feed.ui.PostMapping
import app.kyrn.kaspa.KaspaWalletRuntime

private fun pictureOf(p: ProfileData?): String? =
    p?.picture?.takeIf { it.startsWith("https://") }

@Composable
fun SearchHost(
    query: String = "",
    onQueryChange: ((String) -> Unit)? = null,
    listState: androidx.compose.foundation.lazy.LazyListState = androidx.compose.foundation.lazy.rememberLazyListState()
) {
    val context = LocalContext.current
    val profiles by FeedNetwork.profiles.collectAsState()
    val feedPosts by FeedNetwork.posts.collectAsState()
    val statsMap by FeedNetwork.stats.collectAsState()
    val follows by FeedNetwork.follows.collectAsState()
    val account by FeedAccount.state.collectAsState()
    val suggestionKeys by ForYouFeed.suggestions.collectAsState()
    val ownPub = account.publicKeyHex
    val db = remember(context) { FeedDatabase.getInstance(context) }
    val walletEngine = remember(context) { KaspaWalletRuntime.engine(context) }
    val walletState by walletEngine.state.collectAsState()
    val basePayments = rememberBasePayments()
    val inFlightTipPostIds by WalletSendScope.inFlightTipPostIds.collectAsState()

    var localQuery by remember { mutableStateOf(query) }
    val activeQuery = if (onQueryChange != null) query else localQuery
    fun setQuery(next: String) {
        if (onQueryChange != null) onQueryChange(next) else localQuery = next
    }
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
            val starter = StarterPacks.currentStarterFollows(context)
                .flatMap { FeedNetwork.getPostsByAuthor(context, it) }
            SearchLogic.topTopics(starter)
        }
    }
    LaunchedEffect(activeQuery.isBlank()) {
        while (activeQuery.isBlank()) {
            nearby = try {
                GatewayService.shared.verifiedNearbyAccountPeers().map { it.nostrPubkeyHex.lowercase() }.distinct()
            } catch (_: Exception) {
                emptyList()
            }
            kotlinx.coroutines.delay(5_000)
        }
    }
    LaunchedEffect(suggestionKeys, nearby) { FeedNetwork.queueProfiles(suggestionKeys + nearby) }
    LaunchedEffect(activeQuery, online) {
        val q = activeQuery.trim()
        dbPosts = if (q.isEmpty()) emptyList() else withContext(Dispatchers.IO) {
            try { db.searchPosts(if (SearchLogic.isHashtagQuery(q)) "#" + SearchLogic.hashtagOf(q) else q, 60) } catch (_: Exception) { emptyList() }
        }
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

    val trimmed = activeQuery.trim()
    val now = System.currentTimeMillis() / 1000
    fun nameOf(pub: String) = profiles[pub]?.shownName ?: FeedKeys.shortNpub(pub)

    val parsedKey = remember(trimmed, ownPub) {
        (FeedKeys.parsePublicKey(trimmed, ownPub) as? FeedKeys.PublicParseResult.Ok)?.publicKeyHex
    }
    LaunchedEffect(parsedKey) { parsedKey?.let { FeedNetwork.queueProfile(it) } }
    val peopleKeys = remember(trimmed, profiles, parsedKey) {
        (listOfNotNull(parsedKey) + SearchLogic.matchPeople(trimmed, profiles)).distinct()
    }
    val deletedIds by FeedNetwork.deletedPostIds.collectAsState()
    val matchedPosts = remember(trimmed, feedPosts, dbPosts, relayHashtagPosts, deletedIds) {
        val visiblePosts = (feedPosts + dbPosts + relayHashtagPosts)
            .distinctBy { it.id }
            .filterNot { it.id.trim().lowercase() in deletedIds }
        SearchLogic.matchPosts(trimmed, visiblePosts)
    }
    var extraStats by remember { mutableStateOf<Map<String, FeedDatabase.PostStats>>(emptyMap()) }
    val matchedIds = remember(matchedPosts) { matchedPosts.map { it.id } }
    LaunchedEffect(matchedIds, ownPub) {
        val missing = matchedIds.filter { it !in statsMap }
        extraStats = if (missing.isEmpty()) {
            emptyMap()
        } else {
            withContext(Dispatchers.IO) {
                try { db.getPostStats(missing, ownPub) } catch (_: Exception) { emptyMap() }
            }
        }
    }
    val postRows = remember(
        matchedPosts, profiles, ownPub, statsMap, extraStats,
        walletState.payments, inFlightTipPostIds, basePayments
    ) {
        matchedPosts.map { p ->
            val isOwn = ownPub != null && p.pubkey.equals(ownPub, ignoreCase = true)
            val postStats = statsMap[p.id] ?: extraStats[p.id]
            val tipState = TipHostLogic.tipStateForPost(
                isOwn = isOwn,
                postId = p.id,
                pendingUndoPostIds = emptySet(),
                payments = walletState.payments,
                inFlightTipPostIds = inFlightTipPostIds,
                basePayments = basePayments,
                tippedByMe = postStats?.tippedByMe == true
            )
            SearchPostRow(
                id = p.id,
                name = nameOf(p.pubkey),
                handle = PostMapping.handleFor(profiles[p.pubkey], p.pubkey),
                time = FeedFormat.age(now, p.createdAt.toLong()),
                text = p.text,
                tippedByMe = TipHostLogic.isTippedMark(tipState)
            )
        }
    }

    val nearbyPeopleRows = remember(nearby, profiles) {
        nearby.take(12).map {
            SearchNearbyPerson(it, nameOf(it), nameOf(it).substringBefore(' '), pictureOf(profiles[it]))
        }
    }
    val suggestionRows = remember(suggestionKeys, profiles, follows) {
        suggestionKeys.map {
            SearchSuggestion(
                pubkey = it,
                name = nameOf(it),
                bio = profiles[it]?.about?.take(100).orEmpty(),
                following = it in follows,
                avatarUrl = pictureOf(profiles[it])
            )
        }
    }
    val peopleRows = remember(peopleKeys, profiles) {
        peopleKeys.map {
            SearchPersonRow(
                it,
                nameOf(it),
                PostMapping.handleFor(profiles[it], it),
                pictureOf(profiles[it])
            )
        }
    }

    Column(Modifier.fillMaxSize().statusBarsPadding().imePadding()) {
        SearchScreen(
            state = SearchUiState(
                query = activeQuery,
                secretKeyWarning = secretWarning,
                nearbyPeople = nearbyPeopleRows,
                suggestions = suggestionRows,
                topics = topics,
                people = peopleRows,
                posts = postRows
            ),
            on = SearchActions(
                onQueryChange = {
                    val (safe, warn) = FeedKeys.guardPublicInput(it, ownPub)
                    setQuery(safe)
                    secretWarning = warn
                },
                onClear = { setQuery(""); secretWarning = null },
                onOpenPerson = { openAuthor(it, ownPub?.lowercase()) },
                onFollow = { FeedNetwork.toggleFollowInBackground(context, it) },
                onTopic = { setQuery(it) },
                onOpenPost = { ShellNavigator.openThread(it) }
            ),
            listState = listState
        )
    }
}
