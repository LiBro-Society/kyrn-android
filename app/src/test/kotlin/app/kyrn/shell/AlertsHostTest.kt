package app.kyrn.shell

import app.kyrn.feed.AlertGroup
import app.kyrn.feed.AlertGroupKind
import app.kyrn.ui.screens.alerts.AlertCheckedNetwork
import org.junit.Assert.assertEquals
import org.junit.Test

class AlertsHostTest {
    private fun group(kind: AlertGroupKind, baseTip: Boolean = false) = AlertGroup(
        id = "g1",
        kind = kind,
        actors = listOf("aa".repeat(32)),
        targetPostId = "bb".repeat(32),
        amountText = if (kind == AlertGroupKind.TIP) "5.00" else null,
        snippet = null,
        createdAt = 1_750_000_000,
        unread = true,
        baseTip = baseTip
    )

    @Test
    fun checkedNetworkDistinguishesKaspaBaseAndNonTip() {
        assertEquals(AlertCheckedNetwork.KASPA, checkedNetworkOf(group(AlertGroupKind.TIP, baseTip = false)))
        assertEquals(AlertCheckedNetwork.BASE, checkedNetworkOf(group(AlertGroupKind.TIP, baseTip = true)))
        assertEquals(AlertCheckedNetwork.NONE, checkedNetworkOf(group(AlertGroupKind.LIKE)))
        assertEquals(AlertCheckedNetwork.NONE, checkedNetworkOf(group(AlertGroupKind.REPOST)))
        assertEquals(AlertCheckedNetwork.NONE, checkedNetworkOf(group(AlertGroupKind.REPLY)))
        assertEquals(AlertCheckedNetwork.NONE, checkedNetworkOf(group(AlertGroupKind.MENTION)))
        assertEquals(AlertCheckedNetwork.NONE, checkedNetworkOf(group(AlertGroupKind.FOLLOW)))
    }
}
