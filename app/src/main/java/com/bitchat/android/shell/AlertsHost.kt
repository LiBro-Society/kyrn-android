package com.bitchat.android.shell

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
import com.bitchat.android.R
import com.bitchat.android.feed.AlertGroup
import com.bitchat.android.feed.AlertGroupKind
import com.bitchat.android.feed.AlertTemplates
import com.bitchat.android.feed.AlertsLogic
import com.bitchat.android.feed.FeedAccount
import com.bitchat.android.feed.FeedFormat
import com.bitchat.android.feed.FeedKeys
import com.bitchat.android.feed.FeedNetwork
import com.bitchat.android.feed.FollowCounts
import com.bitchat.android.ui.screens.alerts.AlertKind
import com.bitchat.android.ui.screens.alerts.AlertRow
import com.bitchat.android.ui.screens.alerts.AlertsActions
import com.bitchat.android.ui.screens.alerts.AlertsScreen
import com.bitchat.android.ui.screens.alerts.AlertsTab
import com.bitchat.android.ui.screens.alerts.AlertsUiState

private fun AlertGroupKind.toUi(): AlertKind = when (this) {
    AlertGroupKind.TIP -> AlertKind.TIP
    AlertGroupKind.LIKE -> AlertKind.LIKE
    AlertGroupKind.REPOST -> AlertKind.REPOST
    AlertGroupKind.REPLY -> AlertKind.REPLY
    AlertGroupKind.MENTION -> AlertKind.MENTION
    AlertGroupKind.FOLLOW -> AlertKind.FOLLOW
}

/**
 * Alerts, live. Rows are grouped ("Jon and 3 others liked your post"); rows newer than your last visit are
 * unread (the tab badge is cleared by the shell when this tab opens). A tip row exists only after the receipt
 * was checked on the Kaspa network, so every tip row carries the chip.
 */
@Composable
fun AlertsHost() {
    val context = LocalContext.current
    val alerts by FeedNetwork.alerts.collectAsState()
    val profiles by FeedNetwork.profiles.collectAsState()
    val account by FeedAccount.state.collectAsState()
    // Read once, during the first composition: the shell moves the "seen" time forward right after.
    val seenAtOpen = remember { AlertsSeen.get(context) }
    var tab by remember { mutableStateOf(AlertsTab.ALL) }

    DisposableEffect(account.publicKeyHex) {
        FeedNetwork.refreshAlerts(context)
        onDispose { FeedNetwork.stopAlerts(context) }
    }

    val templates = AlertTemplates(
        liked = context.getString(R.string.p5_alert_liked),
        likedOthers = context.getString(R.string.p5_alert_liked_others),
        reposted = context.getString(R.string.p5_alert_reposted),
        repostedOthers = context.getString(R.string.p5_alert_reposted_others),
        replied = context.getString(R.string.p5_alert_replied),
        mentioned = context.getString(R.string.p5_alert_mentioned),
        tipped = context.getString(R.string.p5_alert_tipped),
        followed = context.getString(R.string.p5_alert_followed),
        followedOthers = context.getString(R.string.p5_alert_followed_others),
        tippedUnsigned = context.getString(R.string.p5_alert_tipped_unsigned)
    )
    val now = System.currentTimeMillis() / 1000
    var followers by remember { mutableStateOf<List<Pair<String, Int>>>(emptyList()) }
    LaunchedEffect(account.publicKeyHex) {
        val me = account.publicKeyHex ?: return@LaunchedEffect
        FollowCounts.fetchFollowerEvents(context, me)?.let { (events, _) -> followers = FollowCounts.newFollowers(events, me) }
    }
    LaunchedEffect(followers) { FeedNetwork.queueProfiles(followers.map { it.first }) }
    val groups = remember(alerts, seenAtOpen, followers) {
        AlertsLogic.withFollows(
            AlertsLogic.group(alerts, seenAtOpen),
            AlertsLogic.recentFollowGroup(followers, seenAtOpen, now)
        )
    }
    val shown = if (tab == AlertsTab.MENTIONS) AlertsLogic.mentionsOnly(groups) else groups
    fun nameOf(pub: String) = if (pub.isBlank()) "" else profiles[pub]?.shownName ?: FeedKeys.shortNpub(pub)

    val rows = shown.map { g: AlertGroup ->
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
            avatarUrl = first.takeIf { it.isNotBlank() }?.let { profiles[it]?.picture?.takeIf { u -> u.startsWith("https://") } }
        )
    }

    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        AlertsScreen(
            state = AlertsUiState(tab = tab, rows = rows),
            on = AlertsActions(
                onTab = { tab = it },
                onOpenRow = { id ->
                    val g = shown.firstOrNull { it.id == id } ?: return@AlertsActions
                    val target = g.targetPostId
                    val first = g.actors.firstOrNull().orEmpty()
                    if (!target.isNullOrBlank()) ShellNavigator.openThread(target)
                    else if (first.isNotBlank()) openAuthor(first, account.publicKeyHex?.lowercase())
                }
            )
        )
    }
}
