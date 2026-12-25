package app.kyrn.shell

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import app.kyrn.R
import app.kyrn.feed.AlertGroup
import app.kyrn.feed.AlertGroupKind
import app.kyrn.feed.AlertTemplates
import app.kyrn.feed.AlertsLogic
import app.kyrn.feed.FeedAccount
import app.kyrn.feed.FeedFormat
import app.kyrn.feed.FeedKeys
import app.kyrn.feed.FeedNetwork
import app.kyrn.feed.FollowCounts
import app.kyrn.ui.screens.alerts.AlertCheckedNetwork
import app.kyrn.ui.screens.alerts.AlertKind
import app.kyrn.ui.screens.alerts.AlertRow
import app.kyrn.ui.screens.alerts.AlertsActions
import app.kyrn.ui.screens.alerts.AlertsScreen
import app.kyrn.ui.screens.alerts.AlertsTab
import app.kyrn.ui.screens.alerts.AlertsUiState

private fun AlertGroupKind.toUi(): AlertKind = when (this) {
    AlertGroupKind.TIP -> AlertKind.TIP
    AlertGroupKind.LIKE -> AlertKind.LIKE
    AlertGroupKind.REPOST -> AlertKind.REPOST
    AlertGroupKind.REPLY -> AlertKind.REPLY
    AlertGroupKind.MENTION -> AlertKind.MENTION
    AlertGroupKind.FOLLOW -> AlertKind.FOLLOW
}

internal fun checkedNetworkOf(group: AlertGroup): AlertCheckedNetwork = when {
    group.kind != AlertGroupKind.TIP -> AlertCheckedNetwork.NONE
    group.baseTip -> AlertCheckedNetwork.BASE
    else -> AlertCheckedNetwork.KASPA
}

@Composable
fun AlertsHost(
    tab: AlertsTab = AlertsTab.ALL,
    onTabChange: ((AlertsTab) -> Unit)? = null,
    listState: androidx.compose.foundation.lazy.LazyListState = androidx.compose.foundation.lazy.rememberLazyListState()
) {
    val context = LocalContext.current
    val alerts by FeedNetwork.alerts.collectAsState()
    val profiles by FeedNetwork.profiles.collectAsState()
    val account by FeedAccount.state.collectAsState()
    val seenAtOpen = remember { AlertsSeen.get(context) }
    var localTab by remember { mutableStateOf(tab) }
    val activeTab = if (onTabChange != null) tab else localTab

    DisposableEffect(account.publicKeyHex) {
        FeedNetwork.refreshAlerts(context)
        onDispose { FeedNetwork.stopAlerts(context) }
    }

    val templates = remember(context) {
        AlertTemplates(
            liked = context.getString(R.string.p5_alert_liked),
            likedOthers = context.getString(R.string.p5_alert_liked_others),
            reposted = context.getString(R.string.p5_alert_reposted),
            repostedOthers = context.getString(R.string.p5_alert_reposted_others),
            replied = context.getString(R.string.p5_alert_replied),
            mentioned = context.getString(R.string.p5_alert_mentioned),
            tipped = context.getString(R.string.p5_alert_tipped),
            followed = context.getString(R.string.p5_alert_followed),
            followedOthers = context.getString(R.string.p5_alert_followed_others),
            tippedUnsigned = context.getString(R.string.p5_alert_tipped_unsigned),
            tippedBase = context.getString(R.string.p5_alert_tipped_base),
            tippedBaseUnsigned = context.getString(R.string.p5_alert_tipped_base_unsigned)
        )
    }
    var followers by remember { mutableStateOf<List<Pair<String, Int>>>(emptyList()) }
    LaunchedEffect(account.publicKeyHex) {
        val me = account.publicKeyHex ?: return@LaunchedEffect
        FollowCounts.fetchFollowerEvents(context, me)?.let { (events, _) -> followers = FollowCounts.newFollowers(events, me) }
    }
    LaunchedEffect(followers) { FeedNetwork.queueProfiles(followers.map { it.first }) }
    val groups = remember(alerts, seenAtOpen, followers) {
        val now = System.currentTimeMillis() / 1000
        AlertsLogic.withFollows(
            AlertsLogic.group(alerts, seenAtOpen),
            AlertsLogic.recentFollowGroup(followers, seenAtOpen, now)
        )
    }
    val shown = remember(groups, activeTab) {
        if (activeTab == AlertsTab.MENTIONS) AlertsLogic.mentionsOnly(groups) else groups
    }

    val rows = remember(shown, profiles, templates) {
        val now = System.currentTimeMillis() / 1000
        fun nameOf(pub: String) = if (pub.isBlank()) "" else profiles[pub]?.shownName ?: FeedKeys.shortNpub(pub)
        shown.map { g: AlertGroup ->
            val first = g.actors.firstOrNull().orEmpty()
            AlertRow(
                id = g.id,
                pubkey = first,
                name = nameOf(first),
                kind = g.kind.toUi(),
                text = AlertsLogic.sentence(g, nameOf(first), templates),
                sub = g.snippet,
                time = FeedFormat.age(now, g.createdAt.toLong()),
                unread = g.unread,
                checkedOnNetwork = g.kind == AlertGroupKind.TIP,
                checkedNetwork = checkedNetworkOf(g),
                avatarUrl = first.takeIf { it.isNotBlank() }?.let { profiles[it]?.picture?.takeIf { u -> u.startsWith("https://") } }
            )
        }
    }

    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        AlertsScreen(
            state = AlertsUiState(tab = activeTab, rows = rows),
            on = AlertsActions(
                onTab = { next ->
                    if (onTabChange != null) onTabChange(next) else localTab = next
                },
                onOpenRow = { id ->
                    val g = shown.firstOrNull { it.id == id } ?: return@AlertsActions
                    val target = g.targetPostId
                    val first = g.actors.firstOrNull().orEmpty()
                    if (!target.isNullOrBlank()) ShellNavigator.openThread(target)
                    else if (first.isNotBlank()) openAuthor(first, account.publicKeyHex?.lowercase())
                }
            ),
            listState = listState
        )
    }
}
