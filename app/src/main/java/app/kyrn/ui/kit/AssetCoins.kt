package app.kyrn.ui.kit

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.kyrn.shell.AppTheme
import app.kyrn.wallet.AssetId

private val UsdcBlue = Color(0xFF2775CA)
private val EthIndigo = Color(0xFF627EEA)
private val BaseBlue = Color(0xFF0052FF)

@Composable
fun AssetCoinIcon(
    asset: AssetId,
    size: Dp = 36.dp,
    modifier: Modifier = Modifier
) {
    when (asset) {
        AssetId.KAS -> KaspaCoinIcon(size = size, modifier = modifier)
        AssetId.USDC_BASE -> UsdcOnBaseIcon(size = size, modifier = modifier)
        AssetId.ETH_BASE -> EthOnBaseIcon(size = size, modifier = modifier)
    }
}

@Composable
private fun UsdcOnBaseIcon(size: Dp, modifier: Modifier = Modifier) {
    val badgeBorder = AppTheme.colors.surface
    Box(modifier = modifier.size(size), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val s = this.size.minDimension
            val r = s / 2f
            val cx = this.size.width / 2f
            val cy = this.size.height / 2f

            drawCircle(color = UsdcBlue, radius = r, center = Offset(cx, cy))

            val arcInset = s * 0.19f
            val arcSize = Size(s - arcInset * 2f, s - arcInset * 2f)
            val arcStroke = Stroke(width = s * 0.068f, cap = StrokeCap.Round)
            drawArc(
                color = Color.White,
                startAngle = 122f,
                sweepAngle = 116f,
                useCenter = false,
                topLeft = Offset(cx - r + arcInset, cy - r + arcInset),
                size = arcSize,
                style = arcStroke
            )
            drawArc(
                color = Color.White,
                startAngle = -58f,
                sweepAngle = 116f,
                useCenter = false,
                topLeft = Offset(cx - r + arcInset, cy - r + arcInset),
                size = arcSize,
                style = arcStroke
            )

            val stemStroke = s * 0.064f
            drawLine(
                color = Color.White,
                start = Offset(cx, cy - s * 0.24f),
                end = Offset(cx, cy + s * 0.24f),
                strokeWidth = stemStroke,
                cap = StrokeCap.Round
            )
            val sPath = Path().apply {
                moveTo(cx + s * 0.095f, cy - s * 0.115f)
                cubicTo(
                    cx + s * 0.095f, cy - s * 0.185f,
                    cx - s * 0.105f, cy - s * 0.185f,
                    cx - s * 0.105f, cy - s * 0.085f
                )
                cubicTo(
                    cx - s * 0.105f, cy - s * 0.01f,
                    cx + s * 0.11f, cy - s * 0.005f,
                    cx + s * 0.11f, cy + s * 0.085f
                )
                cubicTo(
                    cx + s * 0.11f, cy + s * 0.185f,
                    cx - s * 0.105f, cy + s * 0.185f,
                    cx - s * 0.105f, cy + s * 0.11f
                )
            }
            drawPath(
                path = sPath,
                color = Color.White,
                style = Stroke(width = s * 0.068f, cap = StrokeCap.Round)
            )

            drawBaseCornerBadge(cx = cx, cy = cy, r = r, s = s, borderColor = badgeBorder)
        }
    }
}

@Composable
private fun EthOnBaseIcon(size: Dp, modifier: Modifier = Modifier) {
    val badgeBorder = AppTheme.colors.surface
    Box(modifier = modifier.size(size), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val s = this.size.minDimension
            val r = s / 2f
            val cx = this.size.width / 2f
            val cy = this.size.height / 2f

            drawCircle(color = EthIndigo, radius = r, center = Offset(cx, cy))

            val topY = cy - s * 0.30f
            val midY = cy + s * 0.02f
            val splitY = cy + s * 0.10f
            val botY = cy + s * 0.31f
            val halfW = s * 0.19f

            val upperLeft = Path().apply {
                moveTo(cx, topY)
                lineTo(cx - halfW, midY)
                lineTo(cx, splitY)
                close()
            }
            val upperRight = Path().apply {
                moveTo(cx, topY)
                lineTo(cx + halfW, midY)
                lineTo(cx, splitY)
                close()
            }
            val lowerLeft = Path().apply {
                moveTo(cx, botY)
                lineTo(cx - halfW, midY + s * 0.055f)
                lineTo(cx, splitY + s * 0.055f)
                close()
            }
            val lowerRight = Path().apply {
                moveTo(cx, botY)
                lineTo(cx + halfW, midY + s * 0.055f)
                lineTo(cx, splitY + s * 0.055f)
                close()
            }
            drawPath(upperLeft, color = Color.White)
            drawPath(upperRight, color = Color.White.copy(alpha = 0.78f))
            drawPath(lowerLeft, color = Color.White)
            drawPath(lowerRight, color = Color.White.copy(alpha = 0.78f))

            drawBaseCornerBadge(cx = cx, cy = cy, r = r, s = s, borderColor = badgeBorder)
        }
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawBaseCornerBadge(
    cx: Float,
    cy: Float,
    r: Float,
    s: Float,
    borderColor: Color
) {
    val badgeR = s * 0.21f
    val bx = cx + r - badgeR * 0.85f
    val by = cy + r - badgeR * 0.85f
    drawCircle(color = borderColor, radius = badgeR + s * 0.045f, center = Offset(bx, by))
    drawCircle(color = BaseBlue, radius = badgeR, center = Offset(bx, by))
    val innerR = badgeR * 0.56f
    drawCircle(
        color = Color.White,
        radius = innerR,
        center = Offset(bx, by),
        style = Stroke(width = badgeR * 0.26f)
    )
    drawLine(
        color = BaseBlue,
        start = Offset(bx - badgeR * 0.92f, by),
        end = Offset(bx + badgeR * 0.08f, by),
        strokeWidth = badgeR * 0.30f
    )
}
