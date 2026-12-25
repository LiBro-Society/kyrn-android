package app.kyrn.ui.screens.search

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.kyrn.R
import app.kyrn.shell.AppTheme
import app.kyrn.shell.ShellThemeFor
import app.kyrn.ui.kit.AppIcon
import app.kyrn.ui.kit.Avatar
import app.kyrn.ui.kit.IconButton48
import app.kyrn.ui.kit.icons.AppIcons
import app.kyrn.ui.screens.common.RemoteImage

data class SearchNearbyPerson(
    val pubkey: String,
    val name: String,
    val shortName: String,
    val avatarUrl: String? = null
)

data class SearchSuggestion(
    val pubkey: String,
    val name: String,
    val bio: String,
    val following: Boolean,
    val avatarUrl: String? = null
)

data class SearchPersonRow(
    val pubkey: String,
    val name: String,
    val handle: String,
    val avatarUrl: String? = null
)

data class SearchPostRow(
    val id: String,
    val name: String,
    val handle: String,
    val time: String,
    val text: String,
    val tippedByMe: Boolean = false
)

data class SearchUiState(
    val query: String = "",
    val secretKeyWarning: String? = null,
    val nearbyPeople: List<SearchNearbyPerson> = emptyList(),
    val suggestions: List<SearchSuggestion> = emptyList(),
    val topics: List<String> = emptyList(),
    val people: List<SearchPersonRow> = emptyList(),
    val posts: List<SearchPostRow> = emptyList()
) {
    val showEmpty: Boolean get() = query.isBlank()
    val noResults: Boolean get() = !showEmpty && people.isEmpty() && posts.isEmpty()
}

data class SearchActions(
    val onQueryChange: (String) -> Unit = {},
    val onClear: () -> Unit = {},
    val onOpenPerson: (String) -> Unit = {},
    val onFollow: (String) -> Unit = {},
    val onTopic: (String) -> Unit = {},
    val onOpenPost: (String) -> Unit = {}
)

@Composable
fun SearchScreen(
    state: SearchUiState,
    on: SearchActions,
    modifier: Modifier = Modifier,
    listState: androidx.compose.foundation.lazy.LazyListState = androidx.compose.foundation.lazy.rememberLazyListState()
) {
    val c = AppTheme.colors
    Column(modifier = modifier.fillMaxSize()) {
        SearchField(state.query, on, Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
        state.secretKeyWarning?.let { warning ->
            Text(
                warning,
                style = AppTheme.type.caption,
                color = c.danger,
                modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 8.dp)
            )
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(c.line))
        LazyColumn(state = listState, modifier = Modifier.weight(1f)) {
            if (state.showEmpty) {
                emptyContent(state, on)
            } else {
                resultContent(state, on)
            }
        }
    }
}

@Composable
private fun SearchField(query: String, on: SearchActions, modifier: Modifier) {
    val c = AppTheme.colors
    val label = stringResource(R.string.l2_search_label)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(44.dp)
            .background(c.surface, RoundedCornerShape(22.dp))
            .border(1.dp, c.line, RoundedCornerShape(22.dp))
            .padding(start = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        AppIcon(AppIcons.Search, tint = c.muted, size = 18.dp)
        Spacer(Modifier.width(8.dp))
        Box(Modifier.weight(1f)) {
            if (query.isEmpty()) {
                Text(
                    stringResource(R.string.l2_search_placeholder),
                    style = AppTheme.type.body,
                    color = c.muted
                )
            }
            BasicTextField(
                value = query,
                onValueChange = on.onQueryChange,
                singleLine = true,
                textStyle = AppTheme.type.body.copy(color = c.text),
                cursorBrush = SolidColor(c.accent),
                modifier = Modifier.fillMaxWidth().semantics { contentDescription = label }
            )
        }
        if (query.isNotEmpty()) {
            IconButton48(
                icon = AppIcons.Close,
                contentDescription = stringResource(R.string.l2_search_clear),
                onClick = on.onClear,
                tint = c.muted,
                iconSize = 16.dp
            )
        }
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.emptyContent(state: SearchUiState, on: SearchActions) {
    if (state.nearbyPeople.isNotEmpty()) {
        item(key = "nearby-title", contentType = "section-title") {
            SectionTitle(stringResource(R.string.l2_search_people_nearby), top = 16.dp)
        }
        item(key = "nearby-row", contentType = "nearby-row") {
            NearbyRow(state.nearbyPeople, on)
        }
    }
    item(key = "follow-title", contentType = "section-title") {
        SectionTitle(stringResource(R.string.l2_search_who_to_follow), top = 12.dp, divider = true)
    }
    items(state.suggestions, key = { "suggest-${it.pubkey}" }, contentType = { "suggestion" }) { s ->
        SuggestionRow(s, on)
    }
    item(key = "topics-title", contentType = "section-title") {
        SectionTitle(stringResource(R.string.l2_search_topics), top = 12.dp, divider = true, bottom = 8.dp)
    }
    item(key = "topics", contentType = "topics") {
        TopicChips(state.topics, on)
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.resultContent(state: SearchUiState, on: SearchActions) {
    items(state.people, key = { "person-${it.pubkey}" }, contentType = { "person" }) { p ->
        PersonRow(p, on)
    }
    if (state.posts.isNotEmpty()) {
        item(key = "posts-title", contentType = "section-title") {
            Column(Modifier.fillMaxWidth()) {
                Box(Modifier.fillMaxWidth().height(1.dp).background(AppTheme.colors.line))
                Text(
                    stringResource(R.string.l2_search_posts),
                    style = AppTheme.type.captionSemi,
                    color = AppTheme.colors.muted,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 6.dp)
                )
            }
        }
    }
    items(state.posts, key = { "post-${it.id}" }, contentType = { "post" }) { post ->
        PostRow(post, on)
    }
    if (state.noResults) {
        item(key = "none", contentType = "empty") {
            val c = AppTheme.colors
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 32.dp, vertical = 48.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Box(
                    Modifier
                        .size(52.dp)
                        .clip(CircleShape)
                        .background(c.surface2),
                    contentAlignment = Alignment.Center
                ) {
                    AppIcon(AppIcons.Search, tint = c.muted, size = 22.dp)
                }
                Text(
                    stringResource(R.string.l2_search_nothing, state.query),
                    style = AppTheme.type.small,
                    color = c.muted,
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}

@Composable
private fun NearbyRow(people: List<SearchNearbyPerson>, on: SearchActions) {
    Row(
        Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        people.forEach { p ->
            NearbyChip(p, onClick = { on.onOpenPerson(p.pubkey) })
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TopicChips(topics: List<String>, on: SearchActions) {
    val c = AppTheme.colors
    FlowRow(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 20.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        topics.forEach { t ->
            val shape = RoundedCornerShape(18.dp)
            Box(
                Modifier
                    .height(48.dp)
                    .clip(shape)
                    .clickable(role = Role.Button) { on.onTopic(t) },
                contentAlignment = Alignment.Center
            ) {
                Box(
                    Modifier
                        .height(36.dp)
                        .border(1.dp, c.line2, shape)
                        .padding(horizontal = 14.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(t, style = AppTheme.type.small, color = c.text)
                }
            }
        }
    }
}

@Composable
private fun PersonRow(p: SearchPersonRow, on: SearchActions) {
    val c = AppTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button) { on.onOpenPerson(p.pubkey) }
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Avatar(pubkey = p.pubkey, name = p.name, size = 40.dp, picture = pictureFor(p.avatarUrl))
        Spacer(Modifier.width(12.dp))
        Column {
            Text(p.name, style = AppTheme.type.smallSemi, color = c.text)
            Text(p.handle, style = AppTheme.type.caption, color = c.muted)
        }
    }
}

@Composable
private fun PostRow(post: SearchPostRow, on: SearchActions) {
    val c = AppTheme.colors
    Column(
        Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button) { on.onOpenPost(post.id) }
            .padding(horizontal = 16.dp, vertical = 10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                stringResource(R.string.l2_search_post_meta, post.name, post.handle, post.time),
                style = AppTheme.type.small,
                color = c.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false)
            )
            if (post.tippedByMe) {
                AppIcon(
                    icon = AppIcons.DollarCoinActive,
                    tint = c.accent,
                    size = 14.dp,
                    contentDescription = stringResource(R.string.p5_search_tipped_by_you)
                )
            }
        }
        Text(post.text, style = AppTheme.type.body, color = c.text, modifier = Modifier.padding(top = 2.dp))
    }
    Box(Modifier.fillMaxWidth().height(1.dp).background(c.line))
}

@Composable
private fun SectionTitle(text: String, top: Dp, divider: Boolean = false, bottom: Dp = 4.dp) {
    val c = AppTheme.colors
    Column(Modifier.fillMaxWidth()) {
        if (divider) Box(Modifier.fillMaxWidth().height(1.dp).background(c.line))
        Text(
            text,
            style = AppTheme.type.title3,
            color = c.text,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = top, bottom = bottom)
        )
    }
}

@Composable
private fun NearbyChip(person: SearchNearbyPerson, onClick: () -> Unit) {
    val c = AppTheme.colors
    Column(
        Modifier
            .width(64.dp)
            .clip(RoundedCornerShape(12.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Avatar(pubkey = person.pubkey, name = person.name, size = 56.dp, picture = pictureFor(person.avatarUrl))
        Spacer(Modifier.height(6.dp))
        Text(
            person.shortName,
            style = AppTheme.type.micro,
            color = c.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun SuggestionRow(s: SearchSuggestion, on: SearchActions) {
    val c = AppTheme.colors
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            Modifier
                .weight(1f)
                .clip(RoundedCornerShape(12.dp))
                .clickable(role = Role.Button) { on.onOpenPerson(s.pubkey) }
                .padding(vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Avatar(pubkey = s.pubkey, name = s.name, size = 44.dp, picture = pictureFor(s.avatarUrl))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    s.name,
                    style = AppTheme.type.bodySemi,
                    color = c.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    s.bio,
                    style = AppTheme.type.caption,
                    color = c.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        val label = stringResource(if (s.following) R.string.l2_search_following else R.string.l2_search_follow)
        val shape = RoundedCornerShape(17.dp)
        Box(
            Modifier
                .height(48.dp)
                .clip(shape)
                .clickable(role = Role.Button) { on.onFollow(s.pubkey) },
            contentAlignment = Alignment.Center
        ) {
            Box(
                Modifier
                    .height(34.dp)
                    .background(if (s.following) Color.Transparent else c.text, shape)
                    .border(1.dp, if (s.following) c.line2 else c.text, shape)
                    .padding(horizontal = 14.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(label, style = AppTheme.type.captionSemi, color = if (s.following) c.text else c.bg)
            }
        }
    }
}

private fun pictureFor(url: String?): (@Composable () -> Unit)? {
    if (url == null) return null
    return { RemoteImage(url, null, Modifier.fillMaxSize()) }
}

private val previewState = SearchUiState(
    nearbyPeople = listOf(
        SearchNearbyPerson("a".repeat(64), "Ana Lee", "Ana"),
        SearchNearbyPerson("b".repeat(64), "Ben Okoro", "Ben")
    ),
    suggestions = listOf(
        SearchSuggestion("c".repeat(64), "Cam Diaz", "Local news and notes", following = false),
        SearchSuggestion("d".repeat(64), "Dee Park", "Charging point volunteer", following = true)
    ),
    topics = listOf("#power", "#market", "#nostr")
)

private val resultsState = SearchUiState(
    query = "market",
    people = listOf(SearchPersonRow("e".repeat(64), "Eli Stone", "@eli")),
    posts = listOf(
        SearchPostRow(
            id = "p1",
            name = "Eli Stone",
            handle = "@eli",
            time = "2h",
            text = "Farmers market moves to the old rail yard this Saturday.",
            tippedByMe = true
        ),
        SearchPostRow(
            id = "p2",
            name = "Cam Diaz",
            handle = "@cam",
            time = "5h",
            text = "Fresh tomatoes at the market entrance until noon.",
            tippedByMe = false
        )
    )
)

private val nothingState = SearchUiState(query = "zzzz")

private val secretState = previewState.copy(
    query = "nsec1",
    secretKeyWarning = "That looks like a secret key. It was cleared. Never paste it anywhere but the key import screen."
)

@Preview(name = "Search empty, light", showBackground = true, heightDp = 760)
@Composable
private fun SearchEmptyLight() {
    ShellThemeFor(dark = false, applyToWindow = false) { SearchScreen(previewState, SearchActions()) }
}

@Preview(name = "Search empty, dark", showBackground = true, heightDp = 760)
@Composable
private fun SearchEmptyDark() {
    ShellThemeFor(dark = true, applyToWindow = false) { SearchScreen(previewState, SearchActions()) }
}

@Preview(name = "Search results, light", showBackground = true, heightDp = 560)
@Composable
private fun SearchResultsLight() {
    ShellThemeFor(dark = false, applyToWindow = false) { SearchScreen(resultsState, SearchActions()) }
}

@Preview(name = "Search results, dark", showBackground = true, heightDp = 560)
@Composable
private fun SearchResultsDark() {
    ShellThemeFor(dark = true, applyToWindow = false) { SearchScreen(resultsState, SearchActions()) }
}

@Preview(name = "Search nothing found, light", showBackground = true, heightDp = 400)
@Composable
private fun SearchNothingLight() {
    ShellThemeFor(dark = false, applyToWindow = false) { SearchScreen(nothingState, SearchActions()) }
}

@Preview(name = "Search nothing found, dark", showBackground = true, heightDp = 400)
@Composable
private fun SearchNothingDark() {
    ShellThemeFor(dark = true, applyToWindow = false) { SearchScreen(nothingState, SearchActions()) }
}

@Preview(name = "Search secret key warning, light", showBackground = true, heightDp = 400)
@Composable
private fun SearchSecretLight() {
    ShellThemeFor(dark = false, applyToWindow = false) { SearchScreen(secretState, SearchActions()) }
}

@Preview(name = "Search secret key warning, dark", showBackground = true, heightDp = 400)
@Composable
private fun SearchSecretDark() {
    ShellThemeFor(dark = true, applyToWindow = false) { SearchScreen(secretState, SearchActions()) }
}
