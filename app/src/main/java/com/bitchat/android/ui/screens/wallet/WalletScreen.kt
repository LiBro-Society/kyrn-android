package com.bitchat.android.ui.screens.wallet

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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.bitchat.android.R
import com.bitchat.android.shell.AppTheme
import com.bitchat.android.shell.ShellThemeFor
import com.bitchat.android.ui.kit.AppIcon
import com.bitchat.android.ui.kit.BackButton
import com.bitchat.android.ui.kit.KaspaCoinIcon
import com.bitchat.android.ui.kit.KaspaInlineText
import com.bitchat.android.ui.kit.icons.AppIcons
import com.bitchat.android.ui.screens.chat.PaymentState
import com.bitchat.android.ui.screens.chat.paymentLine

/**
 * One activity row. [title] is formatted ("Tip to Jon Reyes"), [time] is short ("5m", "Mon"),
 * [amountLabel] is already signed and formatted ("−2.00", "+44.50").
 * The state comes from the payment record. Incoming rows always read "Received".
 */
data class ActivityRow(
    val id: String,
    val title: String,
    val time: String,
    val amountLabel: String,
    val outgoing: Boolean,
    val state: PaymentState
)

sealed class WalletProfileBanner {
    data class DifferentWallet(val shortProfileAddress: String) : WalletProfileBanner()
    data object NotPublished : WalletProfileBanner()
}

/**
 * Display state for Wallet. [balance] is formatted with two decimals. [offlineMinutes] is the age
 * of the balance shown while offline (only used when [offline] is true).
 */
data class WalletUiState(
    val balance: String = "",
    val offline: Boolean = false,
    val offlineMinutes: Int = 0,
    val showBackupBanner: Boolean = false,
    val activity: List<ActivityRow> = emptyList(),
    val unreadableMessage: String? = null,
    val profileBanner: WalletProfileBanner? = null,
    val updatingProfileWallet: Boolean = false,
    val apiUnreachable: Boolean = false
)

data class WalletActions(
    val onBack: () -> Unit = {},
    val onSend: () -> Unit = {},
    val onReceive: () -> Unit = {},
    val onBackUpNow: () -> Unit = {},
    val onOpenActivity: (String) -> Unit = {},
    val onRecoveryWords: () -> Unit = {},
    val onBackupFile: () -> Unit = {},
    val onRestoreUnreadable: () -> Unit = {},
    val onUseThisWallet: () -> Unit = {},
    val onRestoreBackup: () -> Unit = {}
)

@Composable
fun WalletScreen(state: WalletUiState, on: WalletActions, modifier: Modifier = Modifier) {
    val c = AppTheme.colors
    Column(modifier = modifier.fillMaxSize()) {
        Row(
            Modifier
                .fillMaxWidth()
                .height(56.dp)
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            BackButton(stringResource(R.string.l2_back), on.onBack)
            Text(stringResource(R.string.l2_wallet_title), style = AppTheme.type.title3, color = c.text)
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(c.line))
        LazyColumn(Modifier.weight(1f)) {
            state.unreadableMessage?.let { msg ->
                item(key = "unreadable") { UnreadableBanner(msg, on) }
            }
            item(key = "balance") { BalanceBlock(state) }
            item(key = "actions") { ActionButtons(on) }
            state.profileBanner?.let { banner ->
                item(key = "profile-wallet-banner") {
                    ProfileWalletSyncBanner(banner, state.updatingProfileWallet, on)
                }
            }
            if (state.showBackupBanner) {
                item(key = "banner") { BackupBanner(on) }
            }
            item(key = "activity-title") {
                Text(
                    stringResource(R.string.l2_activity),
                    style = AppTheme.type.name,
                    color = c.text,
                    modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 6.dp, bottom = 6.dp)
                )
            }
            if (state.activity.isEmpty()) {
                item(key = "empty-activity") {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 6.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(c.surface, RoundedCornerShape(14.dp))
                            .border(1.dp, c.line, RoundedCornerShape(14.dp))
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        contentAlignment = Alignment.CenterStart
                    ) {
                        Text(
                            stringResource(R.string.p5_wallet_no_activity),
                            style = AppTheme.type.small,
                            color = c.muted
                        )
                    }
                }
            } else {
                items(state.activity, key = { it.id }) { row -> ActivityItem(row, on) }
            }
            item(key = "links") { RecoveryAndBackupRows(on) }
            item(key = "end") { Spacer(Modifier.height(16.dp)) }
        }
    }
}

@Composable
private fun UnreadableBanner(message: String, on: WalletActions) {
    val c = AppTheme.colors
    Column(
        Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 14.dp)
            .background(c.surface, RoundedCornerShape(16.dp))
            .border(1.dp, c.danger, RoundedCornerShape(16.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(message, style = AppTheme.type.small, color = c.danger)
        val restoreShape = RoundedCornerShape(18.dp)
        Box(
            Modifier
                .height(36.dp)
                .clip(restoreShape)
                .background(c.text, restoreShape)
                .clickable(role = Role.Button, onClick = on.onRestoreUnreadable)
                .padding(horizontal = 16.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(stringResource(R.string.p5_wallet_restore_action), style = AppTheme.type.smallSemi, color = c.bg)
        }
    }
}

@Composable
private fun BalanceBlock(state: WalletUiState) {
    val c = AppTheme.colors
    Column(
        Modifier
            .fillMaxWidth()
            .padding(top = 28.dp, bottom = 10.dp, start = 20.dp, end = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(stringResource(R.string.l2_balance), style = AppTheme.type.caption, color = c.muted)
        Row(
            Modifier.padding(top = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(state.balance, style = AppTheme.type.display, color = c.text)
            KaspaCoinIcon(size = 24.dp)
        }
        if (state.offline) {
            Text(
                stringResource(R.string.l2_offline_balance, state.offlineMinutes),
                style = AppTheme.type.micro,
                color = c.warn,
                modifier = Modifier.padding(top = 4.dp),
                textAlign = TextAlign.Center
            )
        } else if (state.apiUnreachable) {
            Text(
                stringResource(R.string.p5_kaspa_network_unreachable),
                style = AppTheme.type.micro,
                color = c.warn,
                modifier = Modifier.padding(top = 4.dp),
                textAlign = TextAlign.Center
            )
        }
    }
}

@Composable
private fun ActionButtons(on: WalletActions) {
    val c = AppTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 18.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        PillButton(
            label = stringResource(R.string.l2_wallet_send),
            icon = AppIcons.ArrowUp,
            filled = true,
            onClick = on.onSend,
            modifier = Modifier.weight(1f)
        )
        PillButton(
            label = stringResource(R.string.l2_wallet_receive),
            icon = AppIcons.ArrowDown,
            filled = false,
            onClick = on.onReceive,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun PillButton(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    filled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val c = AppTheme.colors
    val shape = RoundedCornerShape(25.dp)
    Row(
        modifier
            .height(50.dp)
            .clip(shape)
            .background(if (filled) c.accent else Color.Transparent, shape)
            .border(1.dp, if (filled) Color.Transparent else c.line2, shape)
            .clickable(role = Role.Button, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center
    ) {
        AppIcon(icon, tint = if (filled) c.onAccent else c.text, size = 18.dp)
        Spacer(Modifier.width(8.dp))
        Text(label, style = AppTheme.type.button, color = if (filled) c.onAccent else c.text)
    }
}

@Composable
private fun ProfileWalletSyncBanner(
    banner: WalletProfileBanner,
    updating: Boolean,
    on: WalletActions
) {
    val c = AppTheme.colors
    val isMismatch = banner is WalletProfileBanner.DifferentWallet
    val borderColor = if (isMismatch) c.warn else c.line2
    val title = when (banner) {
        is WalletProfileBanner.DifferentWallet -> stringResource(R.string.p5_wallet_profile_mismatch_title)
        WalletProfileBanner.NotPublished -> stringResource(R.string.p5_wallet_profile_not_set_title)
    }
    val body = when (banner) {
        is WalletProfileBanner.DifferentWallet ->
            stringResource(R.string.p5_wallet_profile_mismatch_text, banner.shortProfileAddress)
        WalletProfileBanner.NotPublished ->
            stringResource(R.string.p5_wallet_profile_not_set_text)
    }
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, bottom = 14.dp)
            .background(c.surface, RoundedCornerShape(16.dp))
            .border(1.dp, borderColor, RoundedCornerShape(16.dp))
            .padding(14.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Box(
            Modifier.size(36.dp).background(c.surface2, CircleShape),
            contentAlignment = Alignment.Center
        ) {
            KaspaCoinIcon(size = 22.dp)
        }
        Column(Modifier.weight(1f)) {
            Text(title, style = AppTheme.type.bodySemi, color = c.text)
            KaspaInlineText(
                body,
                style = AppTheme.type.caption,
                color = c.muted,
                modifier = Modifier.padding(top = 2.dp)
            )
            Row(
                Modifier.padding(top = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                val useShape = RoundedCornerShape(18.dp)
                Box(
                    Modifier
                        .height(36.dp)
                        .clip(useShape)
                        .background(c.text, useShape)
                        .clickable(enabled = !updating, role = Role.Button, onClick = on.onUseThisWallet)
                        .padding(horizontal = 16.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        stringResource(if (updating) R.string.p5_wallet_switching else R.string.p5_wallet_use_this_wallet),
                        style = AppTheme.type.smallSemi,
                        color = c.bg
                    )
                }
                if (isMismatch) {
                    val restoreShape = RoundedCornerShape(18.dp)
                    Box(
                        Modifier
                            .height(36.dp)
                            .clip(restoreShape)
                            .border(1.dp, c.line2, restoreShape)
                            .clickable(enabled = !updating, role = Role.Button, onClick = on.onRestoreBackup)
                            .padding(horizontal = 14.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            stringResource(R.string.p5_wallet_restore_backup),
                            style = AppTheme.type.smallSemi,
                            color = c.text
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun BackupBanner(on: WalletActions) {
    val c = AppTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, bottom = 14.dp)
            .background(c.surface, RoundedCornerShape(16.dp))
            .border(1.dp, c.line2, RoundedCornerShape(16.dp))
            .padding(14.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Box(
            Modifier.size(36.dp).background(c.surface2, CircleShape),
            contentAlignment = Alignment.Center
        ) {
            AppIcon(AppIcons.Shield, tint = c.warn, size = 20.dp)
        }
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.l2_backup_banner_title), style = AppTheme.type.bodySemi, color = c.text)
            Text(
                stringResource(R.string.l2_backup_banner_text),
                style = AppTheme.type.caption,
                color = c.muted,
                modifier = Modifier.padding(top = 2.dp)
            )
            val backupShape = RoundedCornerShape(18.dp)
            Box(
                Modifier
                    .padding(top = 10.dp)
                    .height(36.dp)
                    .clip(backupShape)
                    .background(c.text, backupShape)
                    .clickable(role = Role.Button, onClick = on.onBackUpNow)
                    .padding(horizontal = 16.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(stringResource(R.string.l2_backup_banner_action), style = AppTheme.type.smallSemi, color = c.bg)
            }
        }
    }
}

@Composable
private fun ActivityItem(row: ActivityRow, on: WalletActions) {
    val c = AppTheme.colors
    val (stateText, stateColor) = if (row.outgoing) {
        paymentLine(row.state)
    } else {
        stringResource(R.string.l2_pay_received) to c.muted
    }
    val amountColor = when {
        row.outgoing && row.state == PaymentState.FAILED -> c.muted
        row.outgoing -> c.text
        else -> c.accent
    }
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button) { on.onOpenActivity(row.id) }
            .padding(horizontal = 20.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Box(
            Modifier
                .size(40.dp)
                .background(c.surface, CircleShape)
                .border(1.dp, c.line, CircleShape),
            contentAlignment = Alignment.Center
        ) {
            AppIcon(
                if (row.outgoing) AppIcons.ArrowUp else AppIcons.ArrowDown,
                tint = if (row.outgoing) c.text else c.accent,
                size = 18.dp
            )
        }
        Column(Modifier.weight(1f)) {
            Text(row.title, style = AppTheme.type.bodyMedium, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                stringResource(R.string.l2_activity_line, stateText, row.time),
                style = AppTheme.type.caption,
                color = stateColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        KaspaInlineText(row.amountLabel, style = AppTheme.type.bodySemi, color = amountColor)
    }
}

@Composable
private fun RecoveryAndBackupRows(on: WalletActions) {
    val c = AppTheme.colors
    Column(
        Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 28.dp)
            .border(1.dp, c.line, RoundedCornerShape(16.dp))
            .clip(RoundedCornerShape(16.dp))
    ) {
        LinkRow(stringResource(R.string.l2_recovery_words), on.onRecoveryWords)
        Box(Modifier.fillMaxWidth().height(1.dp).background(c.line))
        LinkRow(stringResource(R.string.l2_backup_file), on.onBackupFile)
    }
}

@Composable
private fun LinkRow(label: String, onClick: () -> Unit) {
    val c = AppTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .height(52.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(label, style = AppTheme.type.bodyMedium, color = c.text)
        AppIcon(AppIcons.ChevronRight, tint = c.muted, size = 18.dp)
    }
}

// ----- Previews -----

private val sampleActivity = listOf(
    ActivityRow("w1", "Received from Ana Lee", "5m", "+2.00", outgoing = false, state = PaymentState.CONFIRMED),
    ActivityRow("w2", "Tip to Jon Reyes", "1h", "−1.00", outgoing = true, state = PaymentState.CONFIRMED),
    ActivityRow("w3", "Sent to Lina Haddad", "Mon", "−3.00", outgoing = true, state = PaymentState.SENT),
    ActivityRow("w4", "Tip to Field Notes", "Sun", "−0.50", outgoing = true, state = PaymentState.FAILED),
    ActivityRow("w5", "Tip to Ben Okoro", "Sun", "−0.50", outgoing = true, state = PaymentState.HANDED_NEARBY),
    ActivityRow("w6", "Sent to Cam Diaz", "Sun", "−0.50", outgoing = true, state = PaymentState.SIGNED_WAITING),
    ActivityRow("w7", "Sent to Dee Park", "Sun", "−0.50", outgoing = true, state = PaymentState.ACCEPTED),
    ActivityRow("w8", "Received", "Oct 30", "+44.50", outgoing = false, state = PaymentState.CONFIRMED)
)

private val onlineWallet = WalletUiState(balance = "42.50", showBackupBanner = true, activity = sampleActivity)
private val offlineWallet = WalletUiState(balance = "42.50", offline = true, offlineMinutes = 12, activity = sampleActivity)

@Preview(name = "Wallet, light", showBackground = true, heightDp = 760)
@Composable
private fun WalletLight() {
    ShellThemeFor(dark = false, applyToWindow = false) { WalletScreen(onlineWallet, WalletActions()) }
}

@Preview(name = "Wallet, dark", showBackground = true, heightDp = 760)
@Composable
private fun WalletDark() {
    ShellThemeFor(dark = true, applyToWindow = false) { WalletScreen(onlineWallet, WalletActions()) }
}

@Preview(name = "Wallet offline, light", showBackground = true, heightDp = 760)
@Composable
private fun WalletOfflineLight() {
    ShellThemeFor(dark = false, applyToWindow = false) { WalletScreen(offlineWallet, WalletActions()) }
}

@Preview(name = "Wallet offline, dark", showBackground = true, heightDp = 760)
@Composable
private fun WalletOfflineDark() {
    ShellThemeFor(dark = true, applyToWindow = false) { WalletScreen(offlineWallet, WalletActions()) }
}
