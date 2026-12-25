package app.kyrn.ui.screens.wallet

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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.kyrn.R
import app.kyrn.shell.AppTheme
import app.kyrn.shell.ShellThemeFor
import app.kyrn.ui.kit.AppIcon
import app.kyrn.ui.kit.AssetCoinIcon
import app.kyrn.ui.kit.BackButton
import app.kyrn.ui.kit.icons.AppIcons
import app.kyrn.ui.screens.chat.PaymentState
import app.kyrn.ui.screens.chat.paymentLine
import app.kyrn.wallet.AssetId

enum class ActivityStatusTone { NORMAL, ACCENT, WARN, DANGER, MUTED }

data class WalletAssetRow(
    val asset: AssetId,
    val amountText: String?,
    val usdText: String?,
    val pendingText: String?,
    val unavailable: Boolean = false,
    val lowEthNote: Boolean = false
)

data class ActivityRow(
    val id: String,
    val title: String,
    val time: String,
    val amountLabel: String,
    val outgoing: Boolean,
    val state: PaymentState,
    val asset: AssetId = AssetId.KAS,
    val statusLabelOverride: String? = null,
    val statusTone: ActivityStatusTone? = null
)

sealed class WalletProfileBanner {
    data class DifferentWallet(val shortProfileAddress: String) : WalletProfileBanner()
    data object NotPublished : WalletProfileBanner()
}

data class WalletUiState(
    val balance: String = "",
    val totalUsdText: String? = null,
    val assets: List<WalletAssetRow> = emptyList(),
    val loading: Boolean = false,
    val refreshing: Boolean = false,
    val offline: Boolean = false,
    val offlineMinutes: Int = 0,
    val showBackupBanner: Boolean = false,
    val activity: List<ActivityRow> = emptyList(),
    val unreadableMessage: String? = null,
    val profileBanner: WalletProfileBanner? = null,
    val updatingProfileWallet: Boolean = false,
    val apiUnreachable: Boolean = false,
    val baseUnreachable: Boolean = false
)

data class WalletActions(
    val onBack: () -> Unit = {},
    val onSend: () -> Unit = {},
    val onReceive: () -> Unit = {},
    val onRefresh: () -> Unit = {},
    val onBackUpNow: () -> Unit = {},
    val onOpenActivity: (String) -> Unit = {},
    val onRecoveryWords: () -> Unit = {},
    val onBackupFile: () -> Unit = {},
    val onRestoreUnreadable: () -> Unit = {},
    val onUseThisWallet: () -> Unit = {},
    val onRestoreBackup: () -> Unit = {}
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WalletScreen(state: WalletUiState, on: WalletActions, modifier: Modifier = Modifier) {
    val c = AppTheme.colors
    Column(modifier = modifier.fillMaxSize().background(c.bg)) {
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
        PullToRefreshBox(
            isRefreshing = state.refreshing,
            onRefresh = on.onRefresh,
            modifier = Modifier.weight(1f).fillMaxWidth()
        ) {
            LazyColumn(Modifier.fillMaxSize()) {
                state.unreadableMessage?.let { msg ->
                    item(key = "unreadable", contentType = "unreadable") { UnreadableBanner(msg, on) }
                }
                item(key = "balance", contentType = "balance") { BalanceBlock(state) }
                item(key = "actions", contentType = "actions") { ActionButtons(on) }
                item(key = "assets", contentType = "assets") { AssetCard(state.assets, state.loading) }
                state.profileBanner?.let { banner ->
                    item(key = "profile-wallet-banner", contentType = "profile-wallet-banner") {
                        ProfileWalletSyncBanner(banner, state.updatingProfileWallet, on)
                    }
                }
                if (state.showBackupBanner) {
                    item(key = "banner", contentType = "backup-banner") { BackupBanner(on) }
                }
                item(key = "activity-title", contentType = "section-title") {
                    Text(
                        stringResource(R.string.l2_activity),
                        style = AppTheme.type.name,
                        color = c.text,
                        modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 18.dp, bottom = 4.dp)
                    )
                }
                if (state.activity.isEmpty()) {
                    item(key = "empty-activity", contentType = "empty-activity") {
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
                    items(state.activity, key = { it.id }, contentType = { "activity" }) { row -> ActivityItem(row, on) }
                }
                item(key = "links", contentType = "links") { RecoveryAndBackupRows(on) }
                item(key = "end", contentType = "spacer") { Spacer(Modifier.height(16.dp)) }
            }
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
        val restoreShape = RoundedCornerShape(24.dp)
        Box(
            Modifier
                .heightIn(min = 48.dp)
                .clip(restoreShape)
                .background(c.text, restoreShape)
                .clickable(role = Role.Button, onClick = on.onRestoreUnreadable)
                .padding(horizontal = 18.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(stringResource(R.string.p5_wallet_restore_action), style = AppTheme.type.smallSemi, color = c.bg)
        }
    }
}

@Composable
private fun BalanceBlock(state: WalletUiState) {
    val c = AppTheme.colors
    val hasStatusNote = state.offline || state.apiUnreachable
    val hasTotal = !state.loading && state.totalUsdText != null
    if (!state.loading && !hasTotal && !hasStatusNote) {
        Spacer(Modifier.height(8.dp))
        return
    }
    Column(
        Modifier
            .fillMaxWidth()
            .padding(
                top = if (state.loading || hasTotal) 22.dp else 14.dp,
                bottom = 6.dp,
                start = 20.dp,
                end = 20.dp
            ),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        if (state.loading) {
            Box(
                Modifier
                    .width(148.dp)
                    .height(13.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(c.surface2)
            )
            Box(
                Modifier
                    .padding(top = 8.dp)
                    .width(136.dp)
                    .height(40.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(c.surface2)
            )
        } else if (state.totalUsdText != null) {
            Text(
                stringResource(R.string.p5_wallet_total_label),
                style = AppTheme.type.caption,
                color = c.muted
            )
            Text(
                state.totalUsdText,
                style = AppTheme.type.display.copy(fontSize = 40.sp, letterSpacing = (-0.8).sp),
                color = c.text,
                modifier = Modifier.padding(top = 4.dp)
            )
        }
        if (state.offline) {
            Text(
                stringResource(R.string.l2_offline_balance, state.offlineMinutes),
                style = AppTheme.type.micro,
                color = c.warn,
                modifier = Modifier.padding(top = 6.dp),
                textAlign = TextAlign.Center
            )
        } else if (state.apiUnreachable) {
            Text(
                stringResource(R.string.p5_kaspa_network_unreachable),
                style = AppTheme.type.micro,
                color = c.warn,
                modifier = Modifier.padding(top = 6.dp),
                textAlign = TextAlign.Center
            )
        } else if (state.baseUnreachable) {
            Text(
                stringResource(R.string.p5_base_network_unreachable),
                style = AppTheme.type.micro,
                color = c.warn,
                modifier = Modifier.padding(top = 6.dp),
                textAlign = TextAlign.Center
            )
        }
    }
}

@Composable
private fun ActionButtons(on: WalletActions) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 16.dp),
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
            .heightIn(min = 50.dp)
            .clip(shape)
            .background(if (filled) c.accent else Color.Transparent, shape)
            .border(1.dp, if (filled) Color.Transparent else c.line2, shape)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center
    ) {
        AppIcon(icon, tint = if (filled) c.onAccent else c.text, size = 18.dp)
        Spacer(Modifier.width(8.dp))
        Text(label, style = AppTheme.type.button, color = if (filled) c.onAccent else c.text)
    }
}

@Composable
private fun AssetCard(assets: List<WalletAssetRow>, loading: Boolean) {
    val c = AppTheme.colors
    val rowsToShow = if (assets.isNotEmpty()) {
        assets
    } else {
        listOf(
            WalletAssetRow(AssetId.USDC_BASE, null, null, null),
            WalletAssetRow(AssetId.KAS, null, null, null),
            WalletAssetRow(AssetId.ETH_BASE, null, null, null)
        )
    }
    val shape = RoundedCornerShape(18.dp)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .clip(shape)
            .background(c.surface, shape)
            .border(1.dp, c.line, shape)
    ) {
        rowsToShow.forEachIndexed { index, row ->
            AssetRowItem(row = row, loading = loading)
            if (index < rowsToShow.lastIndex) {
                Box(Modifier.fillMaxWidth().height(1.dp).background(c.line))
            }
        }
    }
}

@Composable
private fun AssetRowItem(row: WalletAssetRow, loading: Boolean) {
    val c = AppTheme.colors
    val name = when (row.asset) {
        AssetId.KAS -> stringResource(R.string.p5_wallet_asset_kas_name)
        AssetId.USDC_BASE -> stringResource(R.string.p5_wallet_asset_usdc_name)
        AssetId.ETH_BASE -> stringResource(R.string.p5_wallet_asset_eth_name)
    }
    val subtitle = when (row.asset) {
        AssetId.KAS -> stringResource(R.string.p5_wallet_asset_kas_sub)
        AssetId.USDC_BASE -> stringResource(R.string.p5_wallet_asset_usdc_sub)
        AssetId.ETH_BASE -> stringResource(R.string.p5_wallet_asset_eth_sub)
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        AssetCoinIcon(asset = row.asset, size = 40.dp)
        Column(Modifier.weight(1f)) {
            Text(
                text = name,
                style = AppTheme.type.bodySemi,
                color = c.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = subtitle,
                style = AppTheme.type.caption,
                color = c.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (!loading && !row.unavailable && row.lowEthNote) {
                Text(
                    text = stringResource(R.string.base_send_low_eth_warning),
                    style = AppTheme.type.micro,
                    color = c.warn,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
        }
        Column(horizontalAlignment = Alignment.End) {
            if (loading) {
                Box(
                    Modifier
                        .width(78.dp)
                        .height(15.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(c.surface2)
                )
                Box(
                    Modifier
                        .padding(top = 6.dp)
                        .width(52.dp)
                        .height(12.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(c.surface2)
                )
            } else if (row.unavailable) {
                Text(
                    text = stringResource(R.string.p5_wallet_not_available),
                    style = AppTheme.type.caption,
                    color = c.muted,
                    textAlign = TextAlign.End
                )
            } else {
                Text(
                    text = row.amountText.orEmpty(),
                    style = AppTheme.type.bodySemi,
                    color = c.text,
                    maxLines = 1,
                    textAlign = TextAlign.End
                )
                val secondary = listOfNotNull(row.usdText, row.pendingText).joinToString(" \u00B7 ")
                if (secondary.isNotEmpty()) {
                    Text(
                        text = secondary,
                        style = AppTheme.type.caption,
                        color = c.muted,
                        maxLines = 1,
                        textAlign = TextAlign.End
                    )
                }
            }
        }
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
            .padding(start = 16.dp, end = 16.dp, top = 14.dp)
            .background(c.surface, RoundedCornerShape(16.dp))
            .border(1.dp, borderColor, RoundedCornerShape(16.dp))
            .padding(14.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Box(
            Modifier.size(36.dp).background(c.surface2, CircleShape),
            contentAlignment = Alignment.Center
        ) {
            AppIcon(AppIcons.Wallet, tint = if (isMismatch) c.warn else c.accent, size = 22.dp)
        }
        Column(Modifier.weight(1f)) {
            Text(title, style = AppTheme.type.bodySemi, color = c.text)
            Text(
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
                val useShape = RoundedCornerShape(24.dp)
                Box(
                    Modifier
                        .heightIn(min = 48.dp)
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
                    val restoreShape = RoundedCornerShape(24.dp)
                    Box(
                        Modifier
                            .heightIn(min = 48.dp)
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
            .padding(start = 16.dp, end = 16.dp, top = 14.dp)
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
            val backupShape = RoundedCornerShape(24.dp)
            Box(
                Modifier
                    .padding(top = 10.dp)
                    .heightIn(min = 48.dp)
                    .clip(backupShape)
                    .background(c.text, backupShape)
                    .clickable(role = Role.Button, onClick = on.onBackUpNow)
                    .padding(horizontal = 18.dp),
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
    val (stateText, stateColor) = if (row.statusLabelOverride != null) {
        val toneColor = when (row.statusTone) {
            ActivityStatusTone.WARN -> c.warn
            ActivityStatusTone.ACCENT -> c.accent
            ActivityStatusTone.DANGER -> c.danger
            ActivityStatusTone.NORMAL,
            ActivityStatusTone.MUTED,
            null -> c.muted
        }
        row.statusLabelOverride to toneColor
    } else if (row.outgoing) {
        paymentLine(row.state)
    } else {
        stringResource(R.string.l2_pay_received) to c.muted
    }
    val iconTint = when (row.statusTone) {
        ActivityStatusTone.WARN -> c.warn
        ActivityStatusTone.ACCENT -> if (row.outgoing) c.text else c.accent
        ActivityStatusTone.NORMAL,
        ActivityStatusTone.DANGER,
        ActivityStatusTone.MUTED -> c.muted
        null -> if (row.outgoing) c.text else c.accent
    }
    val amountColor = when {
        row.statusTone == ActivityStatusTone.DANGER || row.statusTone == ActivityStatusTone.MUTED -> c.muted
        row.outgoing && row.state == PaymentState.FAILED -> c.muted
        row.outgoing -> c.text
        else -> c.accent
    }
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 60.dp)
            .clickable(role = Role.Button) { on.onOpenActivity(row.id) }
            .padding(horizontal = 20.dp, vertical = 8.dp),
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
                tint = iconTint,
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
        Text(row.amountLabel, style = AppTheme.type.bodySemi, color = amountColor, maxLines = 1)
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
            .heightIn(min = 52.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(label, style = AppTheme.type.bodyMedium, color = c.text)
        AppIcon(AppIcons.ChevronRight, tint = c.muted, size = 18.dp)
    }
}

private val sampleFreshAssets = listOf(
    WalletAssetRow(
        asset = AssetId.KAS,
        amountText = "1240.50 \$KAS",
        usdText = "\$34.73",
        pendingText = null
    ),
    WalletAssetRow(
        asset = AssetId.USDC_BASE,
        amountText = "25.00 USDC",
        usdText = "\$25.00",
        pendingText = "1.00 pending"
    ),
    WalletAssetRow(
        asset = AssetId.ETH_BASE,
        amountText = "0.0042 ETH",
        usdText = "\$14.70",
        pendingText = null,
        lowEthNote = true
    )
)

private val sampleStalePriceAssets = listOf(
    WalletAssetRow(
        asset = AssetId.KAS,
        amountText = "1240.50 \$KAS",
        usdText = "\$34.73",
        pendingText = null
    ),
    WalletAssetRow(
        asset = AssetId.USDC_BASE,
        amountText = "25.00 USDC",
        usdText = "\$25.00",
        pendingText = null
    ),
    WalletAssetRow(
        asset = AssetId.ETH_BASE,
        amountText = "0.0042 ETH",
        usdText = null,
        pendingText = null
    )
)

private val sampleBaseUnavailableAssets = listOf(
    WalletAssetRow(
        asset = AssetId.KAS,
        amountText = "42.50 \$KAS",
        usdText = "\$1.19",
        pendingText = null
    ),
    WalletAssetRow(
        asset = AssetId.USDC_BASE,
        amountText = null,
        usdText = null,
        pendingText = null,
        unavailable = true
    ),
    WalletAssetRow(
        asset = AssetId.ETH_BASE,
        amountText = null,
        usdText = null,
        pendingText = null,
        unavailable = true
    )
)

private val sampleActivity = listOf(
    ActivityRow(
        id = "b1",
        title = "Sent to 0x7a3F\u202691c2",
        time = "2h",
        amountLabel = "\u22125.00 USDC",
        outgoing = true,
        state = PaymentState.SENT,
        asset = AssetId.USDC_BASE,
        statusLabelOverride = "Needs ETH to finish",
        statusTone = ActivityStatusTone.WARN
    ),
    ActivityRow(
        id = "b2",
        title = "Tip to Maya Okafor",
        time = "3m",
        amountLabel = "\u22121.00 USDC",
        outgoing = true,
        state = PaymentState.SENT,
        asset = AssetId.USDC_BASE,
        statusLabelOverride = "Pending",
        statusTone = ActivityStatusTone.NORMAL
    ),
    ActivityRow(
        id = "w1",
        title = "Tip from Field Notes",
        time = "1d",
        amountLabel = "+30.00 \$KAS",
        outgoing = false,
        state = PaymentState.CONFIRMED,
        asset = AssetId.KAS
    ),
    ActivityRow(
        id = "b3",
        title = "Paid Jon Reyes in chat",
        time = "2d",
        amountLabel = "\u22120.005 ETH",
        outgoing = true,
        state = PaymentState.FAILED,
        asset = AssetId.ETH_BASE,
        statusLabelOverride = "Cancelled",
        statusTone = ActivityStatusTone.MUTED
    )
)

private val freshWallet = WalletUiState(
    balance = "1240.50",
    totalUsdText = "\$74.43",
    assets = sampleFreshAssets,
    activity = sampleActivity
)

private val stalePriceWallet = WalletUiState(
    balance = "1240.50",
    totalUsdText = null,
    assets = sampleStalePriceAssets,
    activity = sampleActivity
)

private val baseUnavailableWallet = WalletUiState(
    balance = "42.50",
    totalUsdText = null,
    assets = sampleBaseUnavailableAssets,
    activity = sampleActivity.filter { it.asset == AssetId.KAS }
)

private val loadingWallet = WalletUiState(loading = true)

@Preview(name = "Wallet 3 assets fresh, light", showBackground = true, heightDp = 844, widthDp = 390)
@Composable
private fun WalletLight() {
    ShellThemeFor(dark = false, applyToWindow = false) { WalletScreen(freshWallet, WalletActions()) }
}

@Preview(name = "Wallet 3 assets fresh, dark", showBackground = true, heightDp = 844, widthDp = 390)
@Composable
private fun WalletDark() {
    ShellThemeFor(dark = true, applyToWindow = false) { WalletScreen(freshWallet, WalletActions()) }
}

@Preview(name = "Wallet stale price, light", showBackground = true, heightDp = 844, widthDp = 390)
@Composable
private fun WalletStalePriceLight() {
    ShellThemeFor(dark = false, applyToWindow = false) { WalletScreen(stalePriceWallet, WalletActions()) }
}

@Preview(name = "Wallet stale price, dark", showBackground = true, heightDp = 844, widthDp = 390)
@Composable
private fun WalletStalePriceDark() {
    ShellThemeFor(dark = true, applyToWindow = false) { WalletScreen(stalePriceWallet, WalletActions()) }
}

@Preview(name = "Wallet Base unavailable, light", showBackground = true, heightDp = 844, widthDp = 390)
@Composable
private fun WalletBaseUnavailableLight() {
    ShellThemeFor(dark = false, applyToWindow = false) { WalletScreen(baseUnavailableWallet, WalletActions()) }
}

@Preview(name = "Wallet Base unavailable, dark", showBackground = true, heightDp = 844, widthDp = 390)
@Composable
private fun WalletBaseUnavailableDark() {
    ShellThemeFor(dark = true, applyToWindow = false) { WalletScreen(baseUnavailableWallet, WalletActions()) }
}

@Preview(name = "Wallet loading, light", showBackground = true, heightDp = 844, widthDp = 390)
@Composable
private fun WalletLoadingLight() {
    ShellThemeFor(dark = false, applyToWindow = false) { WalletScreen(loadingWallet, WalletActions()) }
}

@Preview(name = "Wallet loading, dark", showBackground = true, heightDp = 844, widthDp = 390)
@Composable
private fun WalletLoadingDark() {
    ShellThemeFor(dark = true, applyToWindow = false) { WalletScreen(loadingWallet, WalletActions()) }
}
