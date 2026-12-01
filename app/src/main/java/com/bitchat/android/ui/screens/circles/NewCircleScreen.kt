package com.bitchat.android.ui.screens.circles

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bitchat.android.R
import com.bitchat.android.circles.CircleProtocol
import com.bitchat.android.shell.AppTheme
import com.bitchat.android.ui.kit.AppIcon
import com.bitchat.android.ui.kit.BackButton
import com.bitchat.android.ui.kit.icons.AppIcons
import com.bitchat.android.ui.screens.post.AuthorAvatar

data class CircleCandidateUi(
    val pubkey: String,
    val name: String,
    val handle: String,
    val avatarUrl: String?,
    val isNearbyNow: Boolean = false
)

data class NewCircleUiState(
    val name: String = "",
    val query: String = "",
    val selectedPubkeys: Set<String> = emptySet(),
    val nearbyContacts: List<CircleCandidateUi> = emptyList(),
    val followingContacts: List<CircleCandidateUi> = emptyList(),
    val recentContacts: List<CircleCandidateUi> = emptyList()
) {
    val canCreate: Boolean
        get() = name.trim().isNotEmpty() &&
            name.trim().length <= CircleProtocol.MAX_SUBJECT_CHARS &&
            selectedPubkeys.size in CircleProtocol.MIN_OTHER_MEMBERS..CircleProtocol.MAX_OTHER_MEMBERS
}

data class NewCircleActions(
    val onBack: () -> Unit = {},
    val onNameChange: (String) -> Unit = {},
    val onQueryChange: (String) -> Unit = {},
    val onToggleMember: (String) -> Unit = {},
    val onCreate: () -> Unit = {}
)

/**
 * Full-screen New Circle creation flow:
 * - REQUIRED blank "Circle name" field (no auto-name)
 * - Clear upfront fixed-member notice (2-14 others, up to 15 total; cannot be changed later)
 * - Live N / 14 selected counter
 * - Nearby right now · works offline -> Following -> Recent messages, with search filter
 */
@Composable
fun NewCircleScreen(
    state: NewCircleUiState,
    on: NewCircleActions,
    modifier: Modifier = Modifier
) {
    val c = AppTheme.colors
    val canCreate = state.canCreate
    val selectedCount = state.selectedPubkeys.size
    val atMax = selectedCount >= CircleProtocol.MAX_OTHER_MEMBERS

    Column(modifier.fillMaxSize().background(c.bg)) {
        // Top bar
        Row(
            Modifier
                .fillMaxWidth()
                .height(56.dp)
                .padding(start = 4.dp, end = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                BackButton(
                    contentDescription = stringResource(R.string.p5_back),
                    onClick = on.onBack
                )
                Text(
                    text = stringResource(R.string.p5_circles_new_title),
                    style = AppTheme.type.title3,
                    color = c.text,
                    modifier = Modifier.padding(start = 4.dp)
                )
            }
            val pillShape = RoundedCornerShape(18.dp)
            Box(
                Modifier
                    .height(48.dp)
                    .clip(pillShape)
                    .clickable(enabled = canCreate, role = Role.Button, onClick = on.onCreate),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    Modifier
                        .height(36.dp)
                        .clip(pillShape)
                        .background(if (canCreate) c.accent else c.surface2)
                        .padding(horizontal = 18.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = stringResource(R.string.p5_circles_new_create),
                        style = AppTheme.type.bodyBold,
                        color = if (canCreate) c.onAccent else c.muted
                    )
                }
            }
        }
        HorizontalDivider(thickness = 1.dp, color = c.line)

        LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
            item(key = "name-and-notice") {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    // Required blank Circle name field
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = stringResource(R.string.p5_circles_name_label),
                                style = AppTheme.type.captionSemi,
                                color = c.text
                            )
                            Text(
                                text = "${state.name.length}/${CircleProtocol.MAX_SUBJECT_CHARS}",
                                style = AppTheme.type.micro,
                                color = c.muted
                            )
                        }
                        val nameHint = stringResource(R.string.p5_circles_name_hint)
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(c.surface)
                                .border(1.dp, c.line2, RoundedCornerShape(12.dp))
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            contentAlignment = Alignment.CenterStart
                        ) {
                            BasicTextField(
                                value = state.name,
                                onValueChange = { next ->
                                    if (next.length <= CircleProtocol.MAX_SUBJECT_CHARS) on.onNameChange(next)
                                },
                                singleLine = true,
                                textStyle = AppTheme.type.body.copy(color = c.text),
                                cursorBrush = SolidColor(c.accent),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .semantics { contentDescription = nameHint },
                                decorationBox = { inner ->
                                    Box(contentAlignment = Alignment.CenterStart) {
                                        if (state.name.isEmpty()) {
                                            Text(text = nameHint, style = AppTheme.type.body, color = c.muted)
                                        }
                                        inner()
                                    }
                                }
                            )
                        }
                    }

                    // Upfront fixed-member notice
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(c.surface)
                            .border(1.dp, c.line, RoundedCornerShape(12.dp))
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        AppIcon(
                            AppIcons.Shield,
                            tint = c.accent,
                            size = 18.dp,
                            modifier = Modifier.padding(top = 2.dp)
                        )
                        Text(
                            text = stringResource(R.string.p5_circles_fixed_notice),
                            style = AppTheme.type.caption.copy(lineHeight = 18.sp),
                            color = c.muted
                        )
                    }

                    // Live counter + hint
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = stringResource(R.string.p5_circles_selected_counter, selectedCount),
                            style = AppTheme.type.smallBold,
                            color = if (selectedCount >= CircleProtocol.MIN_OTHER_MEMBERS) c.accent else c.text
                        )
                        if (selectedCount < CircleProtocol.MIN_OTHER_MEMBERS) {
                            Text(
                                text = stringResource(R.string.p5_circles_pick_min_hint),
                                style = AppTheme.type.caption,
                                color = c.muted
                            )
                        }
                    }

                    // Search filter
                    val searchHint = stringResource(R.string.p5_circles_search_hint)
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 44.dp)
                            .clip(RoundedCornerShape(22.dp))
                            .background(c.surface)
                            .border(1.dp, c.line, RoundedCornerShape(22.dp))
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        AppIcon(AppIcons.Search, tint = c.muted, size = 18.dp)
                        BasicTextField(
                            value = state.query,
                            onValueChange = on.onQueryChange,
                            singleLine = true,
                            textStyle = AppTheme.type.small.copy(color = c.text),
                            cursorBrush = SolidColor(c.accent),
                            modifier = Modifier
                                .weight(1f)
                                .semantics { contentDescription = searchHint },
                            decorationBox = { inner ->
                                Box(contentAlignment = Alignment.CenterStart) {
                                    if (state.query.isEmpty()) {
                                        Text(text = searchHint, style = AppTheme.type.small, color = c.muted)
                                    }
                                    inner()
                                }
                            }
                        )
                        if (state.query.isNotEmpty()) {
                            Box(
                                Modifier
                                    .size(48.dp)
                                    .clip(CircleShape)
                                    .clickable(role = Role.Button) { on.onQueryChange("") },
                                contentAlignment = Alignment.Center
                            ) {
                                AppIcon(AppIcons.Close, tint = c.muted, size = 16.dp)
                            }
                        }
                    }
                }
                HorizontalDivider(thickness = 1.dp, color = c.line)
            }

            if (state.nearbyContacts.isNotEmpty()) {
                item(key = "hdr-nearby") {
                    SectionHeader(
                        title = stringResource(R.string.p5_circles_section_nearby),
                        accentDot = true
                    )
                }
                items(state.nearbyContacts, key = { "nearby-${it.pubkey}" }) { candidate ->
                    val selected = candidate.pubkey in state.selectedPubkeys
                    CandidateRow(
                        candidate = candidate,
                        selected = selected,
                        enabled = selected || !atMax,
                        onToggle = { on.onToggleMember(candidate.pubkey) }
                    )
                }
            }

            if (state.followingContacts.isNotEmpty()) {
                item(key = "hdr-following") {
                    SectionHeader(title = stringResource(R.string.p5_circles_section_following))
                }
                items(state.followingContacts, key = { "follow-${it.pubkey}" }) { candidate ->
                    val selected = candidate.pubkey in state.selectedPubkeys
                    CandidateRow(
                        candidate = candidate,
                        selected = selected,
                        enabled = selected || !atMax,
                        onToggle = { on.onToggleMember(candidate.pubkey) }
                    )
                }
            }

            if (state.recentContacts.isNotEmpty()) {
                item(key = "hdr-recent") {
                    SectionHeader(title = stringResource(R.string.p5_circles_section_recent))
                }
                items(state.recentContacts, key = { "recent-${it.pubkey}" }) { candidate ->
                    val selected = candidate.pubkey in state.selectedPubkeys
                    CandidateRow(
                        candidate = candidate,
                        selected = selected,
                        enabled = selected || !atMax,
                        onToggle = { on.onToggleMember(candidate.pubkey) }
                    )
                }
            }

            if (state.nearbyContacts.isEmpty() &&
                state.followingContacts.isEmpty() &&
                state.recentContacts.isEmpty()
            ) {
                item(key = "no-candidates") {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 32.dp, vertical = 40.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = stringResource(R.string.p5_circles_no_contacts),
                            style = AppTheme.type.small,
                            color = c.muted
                        )
                    }
                }
            }

            item(key = "new-circle-bottom-spacer") { Spacer(Modifier.height(32.dp)) }
        }
    }
}

@Composable
private fun SectionHeader(title: String, accentDot: Boolean = false) {
    val c = AppTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .background(c.surface)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        if (accentDot) {
            Box(
                Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(c.accent)
            )
        }
        Text(
            text = title,
            style = AppTheme.type.captionSemi,
            color = if (accentDot) c.accent else c.muted
        )
    }
}

@Composable
private fun CandidateRow(
    candidate: CircleCandidateUi,
    selected: Boolean,
    enabled: Boolean,
    onToggle: () -> Unit
) {
    val c = AppTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, role = Role.Checkbox, onClick = onToggle)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        AuthorAvatar(
            pubkey = candidate.pubkey,
            name = candidate.name,
            pictureUrl = candidate.avatarUrl,
            size = 40.dp
        )
        Column(Modifier.weight(1f)) {
            Text(
                text = candidate.name,
                style = AppTheme.type.bodySemi,
                color = if (enabled) c.text else c.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (candidate.handle.isNotBlank()) {
                Text(
                    text = candidate.handle,
                    style = AppTheme.type.micro,
                    color = c.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Box(
            Modifier
                .size(24.dp)
                .clip(CircleShape)
                .background(if (selected) c.accent else c.bg)
                .border(
                    width = 1.5.dp,
                    color = if (selected) c.accent else c.line2,
                    shape = CircleShape
                ),
            contentAlignment = Alignment.Center
        ) {
            if (selected) {
                AppIcon(AppIcons.Check, tint = c.onAccent, size = 15.dp)
            }
        }
    }
    HorizontalDivider(thickness = 1.dp, color = c.line, modifier = Modifier.padding(start = 68.dp))
}
