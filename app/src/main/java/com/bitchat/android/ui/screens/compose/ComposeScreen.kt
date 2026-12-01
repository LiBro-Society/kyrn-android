package com.bitchat.android.ui.screens.compose

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bitchat.android.R
import com.bitchat.android.shell.AppTheme
import com.bitchat.android.shell.ShellThemeFor
import com.bitchat.android.ui.kit.AppIcon
import com.bitchat.android.ui.kit.IconButton48
import com.bitchat.android.ui.kit.SheetHost
import com.bitchat.android.ui.kit.icons.AppIcons
import com.bitchat.android.ui.screens.common.RemoteImage
import com.bitchat.android.ui.screens.post.AuthorAvatar

/**
 * The offline note under the top bar. [None] when online.
 * [NearbyPhone]: no internet, but a phone nearby has it. [Offline]: nobody nearby.
 */
enum class ComposeNote { None, NearbyPhone, Offline }

/** One audience choice in the Compose picker (`circleId == null` means public feed). */
data class ComposeAudienceOption(
    val circleId: String?,
    val label: String,
    val memberCount: Int = 0
)

/** Display values for Compose. [photos] are the attached pictures' URLs, shown as previews. */
data class ComposeUiState(
    val avatarPubkey: String,
    val avatarName: String?,
    val avatarUrl: String? = null,
    val text: String = "",
    val note: ComposeNote = ComposeNote.None,
    val photos: List<String> = emptyList(),
    val audienceOptions: List<ComposeAudienceOption> = emptyList(),
    val selectedCircleId: String? = null,
    val busy: Boolean = false
)

data class ComposeActions(
    val onCancel: () -> Unit = {},
    val onPost: () -> Unit = {},
    val onTextChange: (String) -> Unit = {},
    val onAddPhoto: () -> Unit = {},
    val onRemovePhoto: (String) -> Unit = {},
    val onSelectAudience: (String?) -> Unit = {}
)

@Composable
fun ComposeScreen(state: ComposeUiState, on: ComposeActions, modifier: Modifier = Modifier) {
    val c = AppTheme.colors
    val canPost = (state.text.isNotBlank() || state.photos.isNotEmpty()) && !state.busy
    var showAudienceSheet by remember { mutableStateOf(false) }
    val selectedOption = remember(state.audienceOptions, state.selectedCircleId) {
        state.audienceOptions.firstOrNull { it.circleId == state.selectedCircleId }
            ?: state.audienceOptions.firstOrNull()
    }
    val isPrivateCircle = state.selectedCircleId != null

    Box(modifier.fillMaxSize().background(c.bg)) {
        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(56.dp)
                    .padding(start = 4.dp, end = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                IconButton48(
                    icon = AppIcons.Close,
                    contentDescription = stringResource(R.string.l1_cancel),
                    onClick = on.onCancel
                )
                Box(
                    Modifier
                        .height(48.dp)
                        .clip(RoundedCornerShape(18.dp))
                        .clickable(enabled = canPost, role = Role.Button, onClick = on.onPost),
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        Modifier
                            .height(36.dp)
                            .clip(RoundedCornerShape(18.dp))
                            .background(if (canPost || state.busy) c.accent else c.surface2, RoundedCornerShape(18.dp))
                            .padding(horizontal = 18.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        if (state.busy) {
                            CircularProgressIndicator(
                                color = c.onAccent,
                                strokeWidth = 2.dp,
                                modifier = Modifier.size(16.dp)
                            )
                        } else {
                            Text(
                                text = stringResource(R.string.l1_post_button),
                                style = AppTheme.type.bodyBold,
                                color = if (canPost) c.onAccent else c.muted
                            )
                        }
                    }
                }
            }
            if (state.note != ComposeNote.None) {
                OfflineNote(state.note)
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(start = 16.dp, top = 4.dp, end = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                AuthorAvatar(
                    pubkey = state.avatarPubkey,
                    name = state.avatarName,
                    pictureUrl = state.avatarUrl,
                    size = 42.dp
                )
                Column(Modifier.weight(1f)) {
                    if (state.audienceOptions.size > 1 && selectedOption != null) {
                        AudiencePill(
                            option = selectedOption,
                            onClick = { showAudienceSheet = true }
                        )
                        Spacer(Modifier.height(6.dp))
                    }
                    ComposeField(text = state.text, onChange = on.onTextChange)
                    if (state.photos.isNotEmpty()) {
                        PhotoPreviews(photos = state.photos, onRemove = on.onRemovePhoto)
                    }
                }
            }
            HorizontalDivider(thickness = 1.dp, color = c.line)
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                IconButton48(
                    icon = AppIcons.Image,
                    contentDescription = stringResource(R.string.l1_add_photo),
                    onClick = on.onAddPhoto,
                    tint = c.accent
                )
                Text(
                    text = stringResource(
                        if (isPrivateCircle) R.string.p5_compose_private_footer else R.string.l1_everyone_can_reply
                    ),
                    style = AppTheme.type.caption,
                    color = if (isPrivateCircle) c.accent else c.muted,
                    modifier = Modifier.padding(end = 8.dp)
                )
            }
        }

        SheetHost(
            visible = showAudienceSheet && state.audienceOptions.size > 1,
            onDismiss = { showAudienceSheet = false },
            scrimDescription = stringResource(R.string.p5_close)
        ) {
            AudiencePickerSheetContent(
                options = state.audienceOptions,
                selectedCircleId = state.selectedCircleId,
                onSelect = { circleId ->
                    showAudienceSheet = false
                    on.onSelectAudience(circleId)
                }
            )
        }
    }
}

@Composable
private fun AudiencePill(option: ComposeAudienceOption, onClick: () -> Unit) {
    val c = AppTheme.colors
    val isCircle = option.circleId != null
    val label = if (isCircle) {
        "${option.label} · ${stringResource(R.string.p5_compose_audience_circle_suffix)} ▾"
    } else {
        "${option.label} ▾"
    }
    val shape = RoundedCornerShape(16.dp)
    Row(
        Modifier
            .heightIn(min = 32.dp)
            .clip(shape)
            .background(if (isCircle) c.accentSoft else c.surface)
            .border(1.dp, if (isCircle) c.accent else c.line2, shape)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        if (isCircle) {
            AppIcon(AppIcons.ShieldCheck, tint = c.accent, size = 14.dp)
        }
        Text(
            text = label,
            style = AppTheme.type.captionSemi,
            color = if (isCircle) c.accent else c.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun AudiencePickerSheetContent(
    options: List<ComposeAudienceOption>,
    selectedCircleId: String?,
    onSelect: (String?) -> Unit
) {
    val c = AppTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            text = stringResource(R.string.p5_compose_audience_title),
            style = AppTheme.type.title3,
            color = c.text
        )
        options.forEach { option ->
            val selected = option.circleId == selectedCircleId
            val isCircle = option.circleId != null
            val subtitle = if (isCircle) {
                stringResource(R.string.p5_compose_audience_circle_desc, option.memberCount)
            } else {
                stringResource(R.string.p5_compose_audience_public_desc)
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(if (selected) c.accentSoft else c.bg)
                    .border(1.dp, if (selected) c.accent else c.line, RoundedCornerShape(14.dp))
                    .clickable(role = Role.RadioButton) { onSelect(option.circleId) }
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Box(
                    Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(if (isCircle) c.accentSoft else c.surface),
                    contentAlignment = Alignment.Center
                ) {
                    AppIcon(
                        icon = if (isCircle) AppIcons.ShieldCheck else AppIcons.Home,
                        tint = if (isCircle) c.accent else c.muted,
                        size = 18.dp
                    )
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        text = option.label,
                        style = AppTheme.type.bodySemi,
                        color = c.text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = subtitle,
                        style = AppTheme.type.micro,
                        color = c.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (selected) {
                    AppIcon(AppIcons.Check, tint = c.accent, size = 18.dp)
                }
            }
        }
    }
}

@Composable
private fun OfflineNote(note: ComposeNote) {
    val c = AppTheme.colors
    val nearby = note == ComposeNote.NearbyPhone
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, bottom = 8.dp)
            .clip(RoundedCornerShape(12.dp))
            .border(1.dp, c.line, RoundedCornerShape(12.dp))
            .background(c.surface)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Box(
            Modifier
                .padding(top = 5.dp)
                .size(8.dp)
                .clip(CircleShape)
                .background(if (nearby) c.accent else c.warn)
        )
        Text(
            text = stringResource(if (nearby) R.string.l1_note_nearby_phone else R.string.l1_note_offline),
            style = AppTheme.type.caption.copy(lineHeight = 18.sp),
            color = c.muted
        )
    }
}

@Composable
private fun ComposeField(text: String, onChange: (String) -> Unit) {
    val c = AppTheme.colors
    val placeholder = stringResource(R.string.l1_compose_placeholder)
    BasicTextField(
        value = text,
        onValueChange = onChange,
        textStyle = AppTheme.type.title3.copy(fontWeight = FontWeight.Normal, lineHeight = 26.sp, color = c.text),
        cursorBrush = SolidColor(c.accent),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 100.dp)
            .padding(vertical = 8.dp)
            .semantics { contentDescription = placeholder },
        decorationBox = { inner ->
            Box(contentAlignment = Alignment.TopStart) {
                if (text.isEmpty()) {
                    Text(text = placeholder, style = AppTheme.type.title3.copy(fontWeight = FontWeight.Normal, lineHeight = 26.sp), color = c.muted)
                }
                inner()
            }
        }
    )
}

/** Attached pictures as small previews with a remove button on each. */
@Composable
private fun PhotoPreviews(photos: List<String>, onRemove: (String) -> Unit) {
    val c = AppTheme.colors
    val remove = stringResource(R.string.l1_remove_photo)
    LazyRow(
        contentPadding = PaddingValues(bottom = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        items(photos, key = { it }) { url ->
            Box(Modifier.size(96.dp)) {
                RemoteImage(
                    url = url,
                    description = null,
                    modifier = Modifier
                        .fillMaxSize()
                        .clip(RoundedCornerShape(14.dp))
                        .border(1.dp, c.line, RoundedCornerShape(14.dp))
                )
                // 48 dp touch area; the visible 28 dp disc sits where it did before.
                Box(
                    Modifier
                        .align(Alignment.TopEnd)
                        .offset(x = 6.dp, y = (-6).dp)
                        .size(48.dp)
                        .clip(CircleShape)
                        .semantics { contentDescription = remove }
                        .clickable(role = Role.Button, onClick = { onRemove(url) }),
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        Modifier
                            .size(28.dp)
                            .clip(CircleShape)
                            .background(Color(0x99000000)),
                        contentAlignment = Alignment.Center
                    ) {
                        AppIcon(AppIcons.Close, tint = Color.White, size = 16.dp)
                    }
                }
            }
        }
    }
}

// ---------- previews (fake data only) ----------

private const val PREVIEW_KEY = "3bf0c63fcb93463407af97a5e5ee64fa883d107ef9e558472c4eb9aaaefa459d"

private val previewState = ComposeUiState(avatarPubkey = PREVIEW_KEY, avatarName = "Maya Okafor")

@Composable
private fun PreviewFrame(dark: Boolean, content: @Composable () -> Unit) {
    ShellThemeFor(dark = dark, applyToWindow = false) { content() }
}

@Preview(name = "Compose · empty · dark", heightDp = 844, widthDp = 390)
@Composable
private fun ComposeEmptyDark() = PreviewFrame(true) { ComposeScreen(previewState, ComposeActions()) }

@Preview(name = "Compose · typed · light", heightDp = 844, widthDp = 390)
@Composable
private fun ComposeTypedLight() = PreviewFrame(false) {
    ComposeScreen(previewState.copy(text = "Water point at the school gym is open till 8 tonight."), ComposeActions())
}

@Preview(name = "Compose · nearby phone note · dark", heightDp = 844, widthDp = 390)
@Composable
private fun ComposeNearbyDark() = PreviewFrame(true) {
    ComposeScreen(previewState.copy(text = "Power is out.", note = ComposeNote.NearbyPhone), ComposeActions())
}

@Preview(name = "Compose · offline note · light", heightDp = 844, widthDp = 390)
@Composable
private fun ComposeOfflineLight() = PreviewFrame(false) {
    ComposeScreen(previewState.copy(text = "Power is out.", note = ComposeNote.Offline), ComposeActions())
}

@Preview(name = "Compose · photo attached · dark", heightDp = 844, widthDp = 390)
@Composable
private fun ComposePhotoDark() = PreviewFrame(true) {
    ComposeScreen(
        previewState.copy(text = "Market day.", photos = listOf("preview://one", "preview://two")),
        ComposeActions()
    )
}
