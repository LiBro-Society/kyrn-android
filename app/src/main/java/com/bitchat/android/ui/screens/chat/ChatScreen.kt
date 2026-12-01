package com.bitchat.android.ui.screens.chat

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.bitchat.android.R
import com.bitchat.android.features.media.ChatPhotoTap
import com.bitchat.android.features.media.ChatPhotoViewerState
import com.bitchat.android.shell.AppTheme
import com.bitchat.android.shell.ShellThemeFor
import com.bitchat.android.ui.kit.AppIcon
import com.bitchat.android.ui.kit.Avatar
import com.bitchat.android.ui.kit.BackButton
import com.bitchat.android.ui.kit.IconButton48
import com.bitchat.android.ui.kit.KaspaCoinIcon
import com.bitchat.android.ui.kit.KaspaInlineText
import com.bitchat.android.ui.kit.icons.AppIcons
import com.bitchat.android.ui.screens.common.FullScreenPhotoViewer
import com.bitchat.android.ui.screens.common.RemoteImage
import com.bitchat.android.ui.screens.post.LinkifiedPostText

/** Status line under one of my own text messages. Texts are in strings_p5_l2.xml. */
enum class DeliveryStatus { DELIVERED, DELIVERED_NEARBY, VIA_NEARBY, ON_ITS_WAY, WAITING }

/** Payment state from the local payment record. The network decides the final state. */
enum class PaymentState { SIGNED_WAITING, HANDED_NEARBY, SENT, ACCEPTED, CONFIRMED, FAILED }

sealed interface ChatItem {
    val id: String

    /**
     * A text message. [status] is set only on my messages, as the one-line status under the bubble.
     * [pictures] are remote image URLs drawn under the text (at most four); they are not drawn in a request.
     */
    data class Bubble(
        override val id: String,
        val mine: Boolean,
        val text: String,
        val status: DeliveryStatus? = null,
        val pictures: List<String> = emptyList(),
        val transferProgress: Float? = null,
        val transferFailed: Boolean = false
    ) : ChatItem

    /**
     * A payment card. [counterpartFirstName] is used for "<name> sent" on their side.
     * [checkedOnNetwork] is true only on the receiver's side, after checks pass against their own address.
     */
    data class Payment(
        override val id: String,
        val mine: Boolean,
        val counterpartFirstName: String,
        val amount: String,
        val state: PaymentState,
        val checkedOnNetwork: Boolean = false,
        val verifiedByRelay: Boolean = false,
        val sentToOtherWallet: Boolean = false,
        val apiUnreachable: Boolean = false,
        /** Payer only: shown in place of the plain failed label (another wallet spent the coin first). */
        val failedLine: String? = null
    ) : ChatItem
}

/**
 * Display state for a chat. [isRequest] is true while the conversation is a message request:
 * pictures are not drawn and the text is plain.
 */
data class ChatUiState(
    val name: String = "",
    val pubkey: String = "",
    val avatarUrl: String? = null,
    val nearbyNow: Boolean = false,
    val isRequest: Boolean = false,
    val items: List<ChatItem> = emptyList(),
    val composerText: String = "",
    val coinEnabled: Boolean = false,
    val photoEnabled: Boolean = false,
    val uploadingPhoto: Boolean = false
)

data class ChatActions(
    val onBack: () -> Unit = {},
    val onOpenProfile: () -> Unit = {},
    val onCoin: () -> Unit = {},
    val onAddPhoto: () -> Unit = {},
    val onOpenPayment: (String) -> Unit = {},
    val onLongPressMessage: (String) -> Unit = {},
    val onComposerChange: (String) -> Unit = {},
    val onSend: () -> Unit = {},
    val onRetryPhoto: (String) -> Unit = {}
)

@Composable
fun ChatScreen(state: ChatUiState, on: ChatActions, modifier: Modifier = Modifier) {
    val c = AppTheme.colors
    val listState = rememberLazyListState()
    var previousSize by remember { mutableIntStateOf(0) }
    var viewerState by remember(state.pubkey) { mutableStateOf<ChatPhotoViewerState?>(null) }
    val activeViewer = ChatPhotoTap.reconcileViewerState(
        current = viewerState,
        chatPubkey = state.pubkey,
        isRequest = state.isRequest
    )
    LaunchedEffect(state.pubkey, state.isRequest) {
        viewerState = ChatPhotoTap.reconcileViewerState(
            current = viewerState,
            chatPubkey = state.pubkey,
            isRequest = state.isRequest
        )
    }
    // Newest message at the bottom: jump on initial load, or animate when near bottom or newest is mine.
    LaunchedEffect(state.items.size) {
        val size = state.items.size
        if (size > 0 && size != previousSize) {
            val newestMine = when (val last = state.items.last()) {
                is ChatItem.Bubble -> last.mine
                is ChatItem.Payment -> last.mine
            }
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            val nearBottom = previousSize == 0 || lastVisible >= (previousSize - 2).coerceAtLeast(0)
            if (previousSize == 0) {
                listState.scrollToItem(size - 1)
            } else if (nearBottom || newestMine) {
                listState.animateScrollToItem(size - 1)
            }
        }
        previousSize = size
    }
    Column(modifier = modifier.fillMaxSize()) {
        ChatHeader(state, on)
        Box(Modifier.fillMaxWidth().height(1.dp).background(c.line))
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f).padding(horizontal = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(vertical = 12.dp)
        ) {
            if (state.items.isEmpty()) {
                item(key = "empty", contentType = "empty") {
                    Text(
                        stringResource(R.string.l2_chat_empty),
                        style = AppTheme.type.small,
                        color = c.muted,
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 40.dp)
                            .widthIn(max = 260.dp)
                    )
                }
            }
            items(
                items = state.items,
                key = { it.id },
                contentType = { item ->
                    when (item) {
                        is ChatItem.Bubble -> "bubble"
                        is ChatItem.Payment -> "payment"
                    }
                }
            ) { item ->
                when (item) {
                    is ChatItem.Bubble -> TextBubble(
                        item = item,
                        isRequest = state.isRequest,
                        on = on,
                        onOpenPhoto = { pictures, index, isLoaded ->
                            val resolved = ChatPhotoTap.resolveViewerOnTap(
                                chatPubkey = state.pubkey,
                                isRequest = state.isRequest,
                                isLoaded = isLoaded,
                                pictures = pictures,
                                tappedIndex = index
                            )
                            if (resolved != null) {
                                viewerState = resolved
                            }
                        }
                    )
                    is ChatItem.Payment -> PaymentCard(item, on)
                }
            }
        }
        if (state.uploadingPhoto) {
            LinearProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(3.dp),
                color = c.accent,
                trackColor = c.accent.copy(alpha = 0.2f)
            )
        }
        Composer(state, on)
    }
    if (activeViewer != null) {
        FullScreenPhotoViewer(
            pictures = activeViewer.pictures,
            initialPage = activeViewer.initialPage,
            onDismiss = { viewerState = null }
        )
    }
}

@Composable
private fun ChatHeader(state: ChatUiState, on: ChatActions) {
    val c = AppTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .height(58.dp)
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        BackButton(stringResource(R.string.l2_back), on.onBack)
        Row(
            Modifier
                .weight(1f)
                .clip(RoundedCornerShape(12.dp))
                .clickable(role = Role.Button, onClick = on.onOpenProfile)
                .padding(start = 4.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Avatar(
                pubkey = state.pubkey,
                name = state.name,
                size = 36.dp,
                picture = if (state.isRequest) null else state.avatarUrl?.let { pictureFor(it) }
            )
            Spacer(Modifier.width(10.dp))
            Column {
                Text(
                    state.name,
                    style = AppTheme.type.bodySemi,
                    color = c.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (state.nearbyNow) {
                    Text(stringResource(R.string.l2_nearby_now), style = AppTheme.type.micro, color = c.accent)
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TextBubble(
    item: ChatItem.Bubble,
    isRequest: Boolean,
    on: ChatActions,
    onOpenPhoto: (pictures: List<String>, index: Int, isLoaded: Boolean) -> Unit
) {
    val c = AppTheme.colors
    val bubbleBg = if (item.mine) c.accent else c.bubble
    val bubbleFg = if (item.mine) c.onAccent else c.text
    val shape = RoundedCornerShape(
        topStart = 18.dp,
        topEnd = 18.dp,
        bottomStart = if (item.mine) 18.dp else 6.dp,
        bottomEnd = if (item.mine) 6.dp else 18.dp
    )
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        Column(
            Modifier
                .align(if (item.mine) Alignment.CenterEnd else Alignment.CenterStart)
                .widthIn(max = maxWidth * 0.78f),
            horizontalAlignment = if (item.mine) Alignment.End else Alignment.Start
        ) {
            val bubbleModifier = if (isRequest) {
                Modifier
                    .clip(shape)
                    .background(bubbleBg, shape)
                    .padding(horizontal = 13.dp, vertical = 9.dp)
            } else {
                Modifier
                    .clip(shape)
                    .background(bubbleBg, shape)
                    .combinedClickable(
                        onClick = {},
                        onLongClick = { on.onLongPressMessage(item.id) }
                    )
                    .padding(horizontal = 13.dp, vertical = 9.dp)
            }
            Column(bubbleModifier) {
                if (item.text.isNotBlank()) {
                    if (isRequest) {
                        Text(item.text, style = AppTheme.type.body, color = bubbleFg)
                    } else {
                        LinkifiedPostText(
                            text = item.text,
                            style = AppTheme.type.body,
                            color = bubbleFg,
                            linkColor = if (item.mine) c.onAccent else c.accent,
                            onTextClick = null,
                            onLongPress = { on.onLongPressMessage(item.id) },
                            longPressHandledByParent = true
                        )
                    }
                }
                if (!isRequest) {
                    val visiblePictures = item.pictures.take(MAX_PICTURES)
                    val openPhotoLabel = stringResource(R.string.l1_open_photo)
                    visiblePictures.forEachIndexed { index, url ->
                        var photoLoaded by remember(item.id, index, url) { mutableStateOf(false) }
                        Box(
                            Modifier
                                .padding(top = if (item.text.isNotBlank()) 8.dp else 0.dp)
                                .fillMaxWidth()
                                .height(220.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .then(
                                    if (photoLoaded) {
                                        Modifier
                                            .semantics { contentDescription = openPhotoLabel }
                                            .combinedClickable(
                                                role = Role.Button,
                                                onClick = { onOpenPhoto(visiblePictures, index, photoLoaded) },
                                                onLongClick = { on.onLongPressMessage(item.id) }
                                            )
                                    } else {
                                        Modifier
                                    }
                                )
                        ) {
                            RemoteImage(
                                url = url,
                                description = null,
                                modifier = Modifier.fillMaxSize(),
                                userApproved = true,
                                fit = true,
                                offlinePlaceholder = true,
                                onLoadedChange = { photoLoaded = it }
                            )
                        }
                    }
                    if (item.transferProgress != null && !item.transferFailed) {
                        LinearProgressIndicator(
                            progress = { item.transferProgress.coerceIn(0f, 1f) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 8.dp)
                                .height(4.dp)
                                .clip(RoundedCornerShape(2.dp)),
                            color = if (item.mine) c.onAccent else c.accent,
                            trackColor = (if (item.mine) c.onAccent else c.accent).copy(alpha = 0.25f)
                        )
                    }
                }
            }
            if (item.transferFailed) {
                Box(
                    modifier = Modifier
                        .defaultMinSize(minHeight = 48.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(role = Role.Button) { on.onRetryPhoto(item.id) }
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                    contentAlignment = Alignment.CenterStart
                ) {
                    Text(
                        stringResource(R.string.p5_chat_photo_retry),
                        style = AppTheme.type.badge.copy(fontWeight = FontWeight.Medium),
                        color = c.danger
                    )
                }
            } else {
                item.status?.let { status ->
                    Text(
                        statusText(status),
                        style = AppTheme.type.badge.copy(fontWeight = FontWeight.Normal),
                        color = if (status == DeliveryStatus.ON_ITS_WAY) c.warn else c.muted,
                        modifier = Modifier.padding(start = 6.dp, end = 6.dp, top = 2.dp, bottom = 4.dp)
                    )
                }
            }
        }
    }
}

private const val MAX_PICTURES = 4

@Composable
private fun PaymentCard(item: ChatItem.Payment, on: ChatActions) {
    val c = AppTheme.colors
    val verifiedIncoming = !item.mine && (item.checkedOnNetwork || item.verifiedByRelay)
    val otherWalletIncoming = !item.mine && !verifiedIncoming && item.sentToOtherWallet
    val unverifiedIncoming = !item.mine && !verifiedIncoming && !item.sentToOtherWallet
    val failedLine = item.failedLine
    val (stateText, stateColor) = when {
        otherWalletIncoming -> stringResource(R.string.p5_chat_pay_other_wallet_status) to c.warn
        unverifiedIncoming && item.state == PaymentState.SIGNED_WAITING ->
            stringResource(R.string.p5_chat_pay_offline_pending_status) to c.muted
        unverifiedIncoming -> stringResource(R.string.p5_chat_pay_unverified_status) to c.muted
        item.mine && item.state == PaymentState.FAILED && !failedLine.isNullOrBlank() -> failedLine to c.danger
        else -> paymentLine(item.state)
    }
    val cardShape = RoundedCornerShape(18.dp)
    Box(
        modifier = Modifier.fillMaxWidth(),
        contentAlignment = if (item.mine) Alignment.CenterEnd else Alignment.CenterStart
    ) {
        Column(
            Modifier
                .width(240.dp)
                .clip(cardShape)
                .background(c.surface, cardShape)
                .border(1.dp, c.line2, cardShape)
                .clickable(role = Role.Button) { on.onOpenPayment(item.id) }
                .padding(14.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(36.dp).background(c.accentSoft, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    KaspaCoinIcon(size = 20.dp)
                }
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    KaspaInlineText(
                        when {
                            item.mine -> stringResource(R.string.l2_chat_pay_you_sent)
                            otherWalletIncoming || unverifiedIncoming ->
                                stringResource(R.string.p5_chat_pay_unverified_title, item.counterpartFirstName)
                            else -> stringResource(R.string.l2_chat_pay_they_sent, item.counterpartFirstName)
                        },
                        style = AppTheme.type.caption,
                        color = c.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        item.amount,
                        style = AppTheme.type.title2,
                        color = c.text
                    )
                }
            }
            Row(
                Modifier.fillMaxWidth().padding(top = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(Modifier.size(7.dp).background(stateColor, CircleShape))
                Spacer(Modifier.width(6.dp))
                Text(stateText, style = AppTheme.type.caption, color = stateColor)
            }
            if (item.apiUnreachable) {
                Text(
                    stringResource(R.string.p5_kaspa_network_unreachable),
                    style = AppTheme.type.micro,
                    color = c.warn,
                    modifier = Modifier.padding(top = 6.dp)
                )
            }
            if (item.checkedOnNetwork) {
                Row(
                    Modifier
                        .padding(top = 8.dp)
                        .height(20.dp)
                        .background(c.accentSoft, RoundedCornerShape(10.dp))
                        .padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    AppIcon(AppIcons.Check, tint = c.accent, size = 11.dp)
                    Text(stringResource(R.string.l2_checked_on_network), style = AppTheme.type.badge, color = c.accent)
                }
            }
        }
    }
}

@Composable
private fun Composer(state: ChatUiState, on: ChatActions) {
    val c = AppTheme.colors
    val canSend = state.composerText.isNotBlank()
    Row(
        Modifier
            .fillMaxWidth()
            .background(c.bg)
            .padding(start = 8.dp, end = 8.dp, top = 8.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(CircleShape)
                .clickable(enabled = state.coinEnabled, role = Role.Button, onClick = on.onCoin),
            contentAlignment = Alignment.Center
        ) {
            KaspaCoinIcon(
                size = 22.dp,
                contentDescription = stringResource(R.string.l2_chat_send_kas),
                alpha = if (state.coinEnabled) 1f else 0.35f
            )
        }
        IconButton48(
            icon = AppIcons.Image,
            contentDescription = stringResource(R.string.l1_add_photo),
            onClick = on.onAddPhoto,
            tint = c.muted,
            iconSize = 22.dp,
            enabled = state.photoEnabled
        )
        val fieldShape = RoundedCornerShape(22.dp)
        BasicTextField(
            value = state.composerText,
            onValueChange = on.onComposerChange,
            singleLine = false,
            maxLines = 4,
            textStyle = AppTheme.type.body.copy(color = c.text),
            cursorBrush = SolidColor(c.accent),
            modifier = Modifier
                .weight(1f)
                .heightIn(min = 44.dp, max = 112.dp)
                .clip(fieldShape)
                .background(c.surface, fieldShape)
                .border(1.dp, c.line2, fieldShape),
            decorationBox = { inner ->
                Box(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    contentAlignment = Alignment.CenterStart
                ) {
                    if (state.composerText.isEmpty()) {
                        Text(stringResource(R.string.l2_chat_message_hint), style = AppTheme.type.body, color = c.muted)
                    }
                    inner()
                }
            }
        )
        Box(
            Modifier
                .size(44.dp)
                .clip(CircleShape)
                .background(c.accent.copy(alpha = if (canSend) 1f else 0.5f), CircleShape)
                .clickable(enabled = canSend, role = Role.Button, onClick = on.onSend),
            contentAlignment = Alignment.Center
        ) {
            AppIcon(AppIcons.Send, tint = c.onAccent, size = 20.dp, contentDescription = stringResource(R.string.l2_chat_send))
        }
    }
}

@Composable
private fun statusText(status: DeliveryStatus): String = when (status) {
    DeliveryStatus.DELIVERED -> stringResource(R.string.l2_status_delivered)
    DeliveryStatus.DELIVERED_NEARBY -> stringResource(R.string.l2_status_delivered_nearby)
    DeliveryStatus.VIA_NEARBY -> stringResource(R.string.l2_status_via_nearby)
    DeliveryStatus.ON_ITS_WAY -> stringResource(R.string.l2_status_on_its_way)
    DeliveryStatus.WAITING -> stringResource(R.string.l2_status_waiting)
}

/** Label and colour for a payment state. Shared with the wallet. */
@Composable
internal fun paymentLine(state: PaymentState): Pair<String, Color> {
    val c = AppTheme.colors
    return when (state) {
        PaymentState.SIGNED_WAITING -> stringResource(R.string.l2_pay_queued) to c.warn
        PaymentState.HANDED_NEARBY -> stringResource(R.string.l2_pay_handed) to c.accent
        PaymentState.SENT -> stringResource(R.string.l2_pay_sent) to c.muted
        PaymentState.ACCEPTED -> stringResource(R.string.l2_pay_accepted) to c.muted
        PaymentState.CONFIRMED -> stringResource(R.string.l2_pay_confirmed) to c.accent
        PaymentState.FAILED -> stringResource(R.string.l2_pay_failed) to c.danger
    }
}

/** Picture slot for an avatar: the remote image for a URL. */
private fun pictureFor(url: String): @Composable () -> Unit = { RemoteImage(url, null, Modifier.fillMaxSize()) }

// ----- Previews -----

private val allPaymentStates = listOf(
    ChatItem.Bubble("t1", mine = false, text = "Are you coming to the rail yard Saturday?"),
    ChatItem.Bubble("t2", mine = true, text = "Yes, from 9. Power’s still out here though.", status = DeliveryStatus.DELIVERED_NEARBY),
    ChatItem.Payment("p1", mine = true, counterpartFirstName = "", amount = "2", state = PaymentState.SIGNED_WAITING),
    ChatItem.Payment("p2", mine = true, counterpartFirstName = "", amount = "2", state = PaymentState.HANDED_NEARBY),
    ChatItem.Payment("p3", mine = true, counterpartFirstName = "", amount = "2", state = PaymentState.SENT),
    ChatItem.Payment("p4", mine = true, counterpartFirstName = "", amount = "2", state = PaymentState.ACCEPTED),
    ChatItem.Payment("p5", mine = true, counterpartFirstName = "", amount = "2", state = PaymentState.CONFIRMED),
    ChatItem.Payment("p6", mine = true, counterpartFirstName = "", amount = "2", state = PaymentState.FAILED),
    ChatItem.Payment("p7", mine = false, counterpartFirstName = "Ana", amount = "2", state = PaymentState.CONFIRMED, checkedOnNetwork = true),
    ChatItem.Payment("p8", mine = false, counterpartFirstName = "Ana", amount = "2", state = PaymentState.CONFIRMED),
    ChatItem.Bubble("t3", mine = true, text = "Bringing the spare battery.", status = DeliveryStatus.ON_ITS_WAY),
    ChatItem.Bubble("t4", mine = true, text = "Waiting one.", status = DeliveryStatus.WAITING)
)

private val previewChat = ChatUiState(
    name = "Ana Lee",
    pubkey = "a".repeat(64),
    nearbyNow = true,
    items = allPaymentStates,
    composerText = "",
    coinEnabled = false
)

private val pictureChat = ChatUiState(
    name = "Ben Okoro",
    pubkey = "b".repeat(64),
    items = listOf(
        ChatItem.Bubble("i1", mine = false, text = "Look at the queue.", pictures = listOf("https://example.invalid/a.jpg")),
        ChatItem.Bubble("i2", mine = true, text = "Pictures stay hidden in a request.")
    )
)

private val requestChat = pictureChat.copy(isRequest = true)

private val emptyChat = ChatUiState(name = "Ben Okoro", pubkey = "b".repeat(64), items = emptyList())

@Preview(name = "Chat, light", showBackground = true, heightDp = 760)
@Composable
private fun ChatLight() {
    ShellThemeFor(dark = false, applyToWindow = false) { ChatScreen(previewChat, ChatActions()) }
}

@Preview(name = "Chat, dark", showBackground = true, heightDp = 760)
@Composable
private fun ChatDark() {
    ShellThemeFor(dark = true, applyToWindow = false) { ChatScreen(previewChat, ChatActions()) }
}

@Preview(name = "Chat with pictures, light", showBackground = true, heightDp = 640)
@Composable
private fun ChatPicturesLight() {
    ShellThemeFor(dark = false, applyToWindow = false) { ChatScreen(pictureChat, ChatActions()) }
}

@Preview(name = "Chat request, dark", showBackground = true, heightDp = 640)
@Composable
private fun ChatRequestDark() {
    ShellThemeFor(dark = true, applyToWindow = false) { ChatScreen(requestChat, ChatActions()) }
}

@Preview(name = "Chat empty, light", showBackground = true, heightDp = 400)
@Composable
private fun ChatEmptyLight() {
    ShellThemeFor(dark = false, applyToWindow = false) { ChatScreen(emptyChat, ChatActions()) }
}

@Preview(name = "Chat empty, dark", showBackground = true, heightDp = 400)
@Composable
private fun ChatEmptyDark() {
    ShellThemeFor(dark = true, applyToWindow = false) { ChatScreen(emptyChat, ChatActions()) }
}
