package app.kyrn.ui.kit.icons

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp

object AppIcons {
    val Home by lazy { build("Home", 1.9f, fill = false, HOME) }
    val HomeFilled by lazy { build("HomeFilled", 1.9f, fill = true, HOME) }
    val Search by lazy { build("Search", 1.9f, cap = StrokeCap.Round, paths = SEARCH) }
    val SearchActive by lazy { build("SearchActive", 2.6f, cap = StrokeCap.Round, paths = SEARCH) }
    val Nearby by lazy { build("Nearby", 1.9f, cap = StrokeCap.Round, paths = NEARBY) }
    val NearbyActive by lazy { build("NearbyActive", 2.6f, cap = StrokeCap.Round, paths = NEARBY) }
    val Bell by lazy { build("Bell", 1.9f, fill = false, BELL) }
    val BellFilled by lazy { build("BellFilled", 1.9f, fill = true, BELL) }
    val Mail by lazy { build("Mail", 1.9f, join = StrokeJoin.Round, paths = MAIL) }
    val MailActive by lazy { build("MailActive", 2.6f, join = StrokeJoin.Round, paths = MAIL) }
    val Reply by lazy { build("Reply", 1.8f, join = StrokeJoin.Round, paths = REPLY) }
    val Repost by lazy { build("Repost", 1.8f, cap = StrokeCap.Round, join = StrokeJoin.Round, paths = REPOST) }
    val Swap by lazy { build("Swap", 1.8f, cap = StrokeCap.Round, join = StrokeJoin.Round, paths = SWAP) }
    val Heart by lazy { build("Heart", 1.8f, fill = false, HEART) }
    val HeartFilled by lazy { build("HeartFilled", 1.8f, fill = true, HEART) }
    val Coin by lazy { build("Coin", 1.9f, cap = StrokeCap.Round, join = StrokeJoin.Round, paths = COIN) }
    val DollarCoin by lazy { build("DollarCoin", 1.8f, cap = StrokeCap.Round, join = StrokeJoin.Round, paths = DOLLAR_COIN) }
    val DollarCoinActive by lazy { build("DollarCoinActive", 2.0f, cap = StrokeCap.Round, join = StrokeJoin.Round, paths = DOLLAR_COIN) }
    val Share by lazy { build("Share", 1.8f, cap = StrokeCap.Round, join = StrokeJoin.Round, paths = SHARE) }
    val Back by lazy { build("Back", 2f, cap = StrokeCap.Round, join = StrokeJoin.Round, paths = BACK) }
    val Close by lazy { build("Close", 2f, cap = StrokeCap.Round, paths = CLOSE) }
    val Plus by lazy { build("Plus", 2.4f, cap = StrokeCap.Round, paths = PLUS) }
    val Image by lazy { build("Image", 1.8f, join = StrokeJoin.Round, paths = IMAGE) }
    val Send by lazy { build("Send", 1.8f, join = StrokeJoin.Round, paths = SEND) }
    val Scan by lazy { build("Scan", 1.8f, cap = StrokeCap.Round, paths = SCAN) }
    val Copy by lazy { build("Copy", 1.8f, paths = COPY) }
    val Check by lazy { build("Check", 2.2f, cap = StrokeCap.Round, paths = CHECK) }
    val Clock by lazy { build("Clock", 1.8f, cap = StrokeCap.Round, paths = CLOCK) }
    val Shield by lazy { build("Shield", 1.8f, join = StrokeJoin.Round, paths = SHIELD) }
    val ShieldCheck by lazy { build("ShieldCheck", 1.8f, join = StrokeJoin.Round, paths = SHIELD_CHECK) }
    val Key by lazy { build("Key", 1.8f, cap = StrokeCap.Round, paths = KEY) }
    val Edit by lazy { build("Edit", 1.8f, join = StrokeJoin.Round, paths = EDIT) }
    val Wallet by lazy { build("Wallet", 1.8f, join = StrokeJoin.Round, paths = WALLET) }
    val Settings by lazy { build("Settings", 1.8f, cap = StrokeCap.Round, paths = SETTINGS) }
    val Person by lazy { build("Person", 1.8f, cap = StrokeCap.Round, paths = PERSON) }
    val Play by lazy { build("Play", 0f, fill = true, PLAY, stroke = false) }
    val Pause by lazy { build("Pause", 0f, fill = true, PAUSE, stroke = false) }
    val Volume by lazy { build("Volume", 1.8f, cap = StrokeCap.Round, join = StrokeJoin.Round, paths = VOLUME) }
    val VolumeOff by lazy { build("VolumeOff", 1.8f, cap = StrokeCap.Round, join = StrokeJoin.Round, paths = VOLUME_OFF) }
    val ArrowUp by lazy { build("ArrowUp", 2f, cap = StrokeCap.Round, join = StrokeJoin.Round, paths = ARROW_UP) }
    val ArrowDown by lazy { build("ArrowDown", 2f, cap = StrokeCap.Round, join = StrokeJoin.Round, paths = ARROW_DOWN) }
    val ChevronRight by lazy { build("ChevronRight", 2f, cap = StrokeCap.Round, paths = CHEVRON) }
    val More by lazy { build("More", 0f, fill = true, MORE, stroke = false) }

    val all: List<Pair<String, ImageVector>> by lazy {
        listOf(
            "Home" to Home, "HomeFilled" to HomeFilled, "Search" to Search, "SearchActive" to SearchActive,
            "Nearby" to Nearby, "NearbyActive" to NearbyActive, "Bell" to Bell, "BellFilled" to BellFilled,
            "Mail" to Mail, "MailActive" to MailActive, "Reply" to Reply, "Repost" to Repost, "Swap" to Swap,
            "Heart" to Heart, "HeartFilled" to HeartFilled, "Coin" to Coin,
            "DollarCoin" to DollarCoin, "DollarCoinActive" to DollarCoinActive, "Share" to Share, "Back" to Back,
            "Close" to Close, "Plus" to Plus, "Image" to Image, "Send" to Send, "Scan" to Scan, "Copy" to Copy,
            "Check" to Check, "Clock" to Clock, "Shield" to Shield, "ShieldCheck" to ShieldCheck, "Key" to Key,
            "Edit" to Edit, "Wallet" to Wallet, "Settings" to Settings, "Person" to Person, "Play" to Play,
            "Pause" to Pause, "Volume" to Volume, "VolumeOff" to VolumeOff,
            "ArrowUp" to ArrowUp, "ArrowDown" to ArrowDown, "ChevronRight" to ChevronRight, "More" to More
        )
    }
}

private fun n(v: Float): String = if (v == v.toInt().toFloat()) v.toInt().toString() else v.toString()

private fun circle(cx: Float, cy: Float, r: Float): String =
    "M${n(cx - r)} ${n(cy)}a${n(r)} ${n(r)} 0 1 0 ${n(2 * r)} 0a${n(r)} ${n(r)} 0 1 0 ${n(-2 * r)} 0z"

private fun rect(x: Float, y: Float, w: Float, h: Float, r: Float): String {
    val ar = "a${n(r)} ${n(r)} 0 0 1"
    return "M${n(x + r)} ${n(y)}h${n(w - 2 * r)}$ar ${n(r)} ${n(r)}v${n(h - 2 * r)}$ar ${n(-r)} ${n(r)}" +
        "h${n(-(w - 2 * r))}$ar ${n(-r)} ${n(-r)}v${n(-(h - 2 * r))}$ar ${n(r)} ${n(-r)}z"
}

private fun build(
    name: String,
    width: Float,
    fill: Boolean = false,
    paths: List<String>,
    stroke: Boolean = true,
    cap: StrokeCap = StrokeCap.Butt,
    join: StrokeJoin = StrokeJoin.Miter
): ImageVector {
    val builder = ImageVector.Builder(
        name = name, defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f
    )
    paths.forEachIndexed { index, d ->
        val filled = fill && index == 0
        builder.addPath(
            pathData = PathParser().parsePathString(d).toNodes(),
            fill = if (filled) SolidColor(Color.Black) else null,
            stroke = if (stroke) SolidColor(Color.Black) else null,
            strokeLineWidth = width,
            strokeLineCap = cap,
            strokeLineJoin = join
        )
    }
    return builder.build()
}

private val HOME = listOf("M3 10.5 12 3l9 7.5V20a1 1 0 0 1-1 1h-5v-6h-6v6H4a1 1 0 0 1-1-1z")
private val SEARCH = listOf(circle(11f, 11f, 7f), "m20 20-3.5-3.5")
private val NEARBY = listOf(circle(12f, 12f, 2f), "M7.8 7.8a6 6 0 0 0 0 8.4M16.2 16.2a6 6 0 0 0 0-8.4M5 5a10 10 0 0 0 0 14M19 19a10 10 0 0 0 0-14")
private val BELL = listOf("M6 16V11a6 6 0 0 1 12 0v5l1.5 2h-15z", "M10 20a2 2 0 0 0 4 0")
private val MAIL = listOf(rect(3f, 5f, 18f, 14f, 2f), "m3 7 9 6 9-6")
private val REPLY = listOf("M21 12a8 8 0 0 1-11.6 7.1L4 20l1-4.6A8 8 0 1 1 21 12z")
private val REPOST = listOf("M17 2l3 3-3 3", "M4 11V9a4 4 0 0 1 4-4h12", "M7 22l-3-3 3-3", "M20 13v2a4 4 0 0 1-4 4H4")
private val SWAP = listOf("M16 4l4 4-4 4", "M20 8H4", "M8 20l-4-4 4-4", "M4 16h16")
private val HEART = listOf("M12 20s-7-4.4-7-10a4 4 0 0 1 7-2.6A4 4 0 0 1 19 10c0 5.6-7 10-7 10z")
private val COIN = listOf(
    "M7 5v14",
    "M10 9c0-1.4-1.3-2.2-3-2.2s-3 .8-3 2.2c0 1.4 1.2 2 3 2.5s3 1.1 3 2.6c0 1.5-1.3 2.4-3 2.4s-3-.9-3-2.4",
    "M13.5 6v12",
    "M20 6l-6.5 6 6.5 6"
)
private val DOLLAR_COIN = listOf(
    circle(12f, 12f, 9f),
    "M12 6.8v10.4",
    "M14.6 9.4c0-1.15-1.15-1.9-2.6-1.9s-2.6 0.75-2.6 1.9c0 1.25 1.1 1.75 2.6 2.15s2.6 0.95 2.6 2.2c0 1.25-1.15 2.05-2.6 2.05s-2.6-0.8-2.6-2.05"
)
private val SHARE = listOf("M12 3v12", "m7 8 5-5 5 5", "M5 14v5a2 2 0 0 0 2 2h10a2 2 0 0 0 2-2v-5")
private val BACK = listOf("M15 5l-7 7 7 7")
private val CLOSE = listOf("M6 6l12 12M18 6 6 18")
private val PLUS = listOf("M12 5v14M5 12h14")
private val IMAGE = listOf(rect(3f, 4f, 18f, 16f, 2f), circle(9f, 10f, 2f), "m21 17-5-5-9 8")
private val SEND = listOf("M4 12 20 4l-6 16-3-7z")
private val SCAN = listOf("M4 8V5a1 1 0 0 1 1-1h3M16 4h3a1 1 0 0 1 1 1v3M20 16v3a1 1 0 0 1-1 1h-3M8 20H5a1 1 0 0 1-1-1v-3M8 12h8")
private val COPY = listOf(rect(8f, 8f, 12f, 12f, 2f), "M16 8V5a1 1 0 0 0-1-1H5a1 1 0 0 0-1 1v10a1 1 0 0 0 1 1h3")
private val CHECK = listOf("m5 12 5 5 9-10")
private val CLOCK = listOf(circle(12f, 12f, 8.5f), "M12 7.5V12l3 2")
private val SHIELD = listOf("M12 3 5 6v5c0 5 3 8.5 7 10 4-1.5 7-5 7-10V6z")
private val SHIELD_CHECK = listOf("M12 3 5 6v5c0 5 3 8.5 7 10 4-1.5 7-5 7-10V6z", "m9 12 2 2 4-4")
private val KEY = listOf(circle(8f, 15f, 4f), "m11 12 9-9M16 7l3 3")
private val EDIT = listOf("M4 20h4L19 9l-4-4L4 16z")
private val WALLET = listOf(rect(3f, 6f, 18f, 14f, 2f), "M3 10h18M16 15h2")
private val SETTINGS = listOf("M4 7h10M18 7h2M4 17h4M12 17h8", circle(16f, 7f, 2f), circle(10f, 17f, 2f))
private val PERSON = listOf(circle(12f, 8f, 4f), "M4 21a8 8 0 0 1 16 0")
private val PLAY = listOf("M8 5v14l11-7z")
private val PAUSE = listOf("M7 5h3.5v14H7zM13.5 5H17v14h-3.5z")
private val VOLUME = listOf("M4 9h4l5-4v14l-5-4H4z", "M16.5 8.5a5 5 0 0 1 0 7M19 6a8.5 8.5 0 0 1 0 12")
private val VOLUME_OFF = listOf("M4 9h4l5-4v14l-5-4H4z", "m16 9 6 6M22 9l-6 6")
private val ARROW_UP = listOf("M12 19V5M6 11l6-6 6 6")
private val ARROW_DOWN = listOf("M12 5v14M6 13l6 6 6-6")
private val CHEVRON = listOf("m9 5 7 7-7 7")
private val MORE = listOf("${circle(5f, 12f, 1.6f)} ${circle(12f, 12f, 1.6f)} ${circle(19f, 12f, 1.6f)}")
