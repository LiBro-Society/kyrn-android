package app.kyrn.feed

import app.kyrn.nostr.NostrKind
import app.kyrn.shell.BaseWalletUiLogic
import app.kyrn.wallet.AssetAmount
import app.kyrn.wallet.AssetId

enum class AlertGroupKind { TIP, LIKE, REPOST, REPLY, MENTION, FOLLOW }

data class AlertTemplates(
    val liked: String,
    val likedOthers: String,
    val reposted: String,
    val repostedOthers: String,
    val replied: String,
    val mentioned: String,
    val tipped: String,
    val followed: String = "%1\$s followed you",
    val followedOthers: String = "%1\$s and %2\$d others followed you",
    val tippedUnsigned: String = "Tip · %1\$s \$KAS",
    val tippedBase: String = "%1\$s tipped you %2\$s",
    val tippedBaseUnsigned: String = "Tip · %1\$s"
)

data class AlertGroup(
    val id: String,
    val kind: AlertGroupKind,
    val actors: List<String>,
    val targetPostId: String?,
    val amountText: String?,
    val snippet: String?,
    val createdAt: Int,
    val unread: Boolean,
    val baseTip: Boolean = false
)

object AlertsLogic {
    private val TIP_TEXT = Regex("""^Tipped you ([0-9][0-9.,]*) KAS""")
    private val BASE_TIP_TEXT = Regex("""^Tipped you ([0-9][0-9.,]*) (USDC|ETH)$""")

    fun kindOf(alert: FeedDatabase.FeedAlert): AlertGroupKind? = when (alert.kind) {
        NostrKind.REACTION -> AlertGroupKind.LIKE
        NostrKind.REPOST -> AlertGroupKind.REPOST
        NostrKind.KASPA_TIP_RECEIPT -> AlertGroupKind.TIP
        NostrKind.BASE_TIP_RECEIPT -> AlertGroupKind.TIP
        NostrKind.TEXT_NOTE -> if (alert.targetPostId != null) AlertGroupKind.REPLY else AlertGroupKind.MENTION
        else -> null
    }

    fun tipAmount(text: String): String? = TIP_TEXT.find(text)?.groupValues?.get(1)

    fun baseTipAmount(text: String): String? =
        BASE_TIP_TEXT.find(text)?.let { "${it.groupValues[1]} ${it.groupValues[2]}" }

    fun baseTipAlertText(amount: AssetAmount): String? = when (amount.asset) {
        AssetId.USDC_BASE -> "Tipped you ${BaseWalletUiLogic.formatUsdcAmount(amount)}"
        AssetId.ETH_BASE -> "Tipped you ${BaseWalletUiLogic.formatEthAmount(amount)}"
        else -> null
    }

    fun group(alerts: List<FeedDatabase.FeedAlert>, seenAt: Long): List<AlertGroup> {
        val out = ArrayList<AlertGroup>()
        val grouped = LinkedHashMap<Pair<AlertGroupKind, String?>, MutableList<FeedDatabase.FeedAlert>>()
        for (a in alerts.sortedByDescending { it.createdAt }) {
            val kind = kindOf(a) ?: continue
            if (kind == AlertGroupKind.LIKE || kind == AlertGroupKind.REPOST) {
                grouped.getOrPut(kind to a.targetPostId) { ArrayList() }.add(a)
            } else {
                val baseTip = kind == AlertGroupKind.TIP && a.kind == NostrKind.BASE_TIP_RECEIPT
                out += AlertGroup(
                    id = a.id, kind = kind, actors = listOf(a.actorPubkey.lowercase()), targetPostId = a.targetPostId,
                    amountText = when {
                        kind != AlertGroupKind.TIP -> null
                        baseTip -> baseTipAmount(a.text)
                        else -> tipAmount(a.text)
                    },
                    snippet = if (kind == AlertGroupKind.TIP) null else a.text.takeIf { it.isNotBlank() },
                    createdAt = a.createdAt, unread = a.createdAt > seenAt,
                    baseTip = baseTip
                )
            }
        }
        for ((key, list) in grouped) {
            val actors = list.map { it.actorPubkey.lowercase() }.distinct()
            out += AlertGroup(
                id = list.first().id, kind = key.first, actors = actors, targetPostId = key.second,
                amountText = null, snippet = null,
                createdAt = list.maxOf { it.createdAt }, unread = list.any { it.createdAt > seenAt }
            )
        }
        return out.sortedByDescending { it.createdAt }
    }

    fun followGroup(followers: List<Pair<String, Int>>, seenAt: Long): AlertGroup? {
        val fresh = followers.filter { it.second > seenAt }.sortedByDescending { it.second }
        if (fresh.isEmpty()) return null
        return AlertGroup(
            id = "follow:" + fresh.first().first, kind = AlertGroupKind.FOLLOW, actors = fresh.map { it.first }.distinct(),
            targetPostId = null, amountText = null, snippet = null, createdAt = fresh.first().second, unread = true
        )
    }

    fun recentFollowGroup(
        followers: List<Pair<String, Int>>,
        seenAt: Long,
        nowSeconds: Long,
        windowSeconds: Long = 7L * 86_400L
    ): AlertGroup? {
        val cutoff = nowSeconds - windowSeconds
        val recent = followers
            .filter { it.second >= cutoff || (seenAt > 0L && it.second > seenAt) }
            .sortedByDescending { it.second }
            .take(50)
        if (recent.isEmpty()) return null
        val newestTime = recent.first().second
        val isUnread = seenAt > 0L && newestTime > seenAt
        return AlertGroup(
            id = "follow:" + recent.first().first,
            kind = AlertGroupKind.FOLLOW,
            actors = recent.map { it.first }.distinct(),
            targetPostId = null,
            amountText = null,
            snippet = null,
            createdAt = newestTime,
            unread = isUnread
        )
    }

    fun withFollows(groups: List<AlertGroup>, follow: AlertGroup?): List<AlertGroup> =
        (if (follow == null) groups else groups + follow).sortedByDescending { it.createdAt }

    fun mentionsOnly(groups: List<AlertGroup>): List<AlertGroup> =
        groups.filter { it.kind == AlertGroupKind.REPLY || it.kind == AlertGroupKind.MENTION }

    fun sentence(group: AlertGroup, firstName: String, t: AlertTemplates): String {
        val others = group.actors.size - 1
        return when (group.kind) {
            AlertGroupKind.LIKE -> if (others > 0) String.format(t.likedOthers, firstName, others) else String.format(t.liked, firstName)
            AlertGroupKind.REPOST -> if (others > 0) String.format(t.repostedOthers, firstName, others) else String.format(t.reposted, firstName)
            AlertGroupKind.REPLY -> String.format(t.replied, firstName)
            AlertGroupKind.MENTION -> String.format(t.mentioned, firstName)
            AlertGroupKind.TIP -> {
                val unsigned = group.actors.firstOrNull().isNullOrBlank()
                when {
                    group.baseTip && unsigned -> String.format(t.tippedBaseUnsigned, group.amountText ?: "")
                    group.baseTip -> String.format(t.tippedBase, firstName, group.amountText ?: "")
                    unsigned -> String.format(t.tippedUnsigned, group.amountText ?: "")
                    else -> String.format(t.tipped, firstName, group.amountText ?: "")
                }
            }
            AlertGroupKind.FOLLOW -> if (others > 0) String.format(t.followedOthers, firstName, others) else String.format(t.followed, firstName)
        }
    }
}
