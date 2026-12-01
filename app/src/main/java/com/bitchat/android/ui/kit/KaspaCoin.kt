package com.bitchat.android.ui.kit

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.unit.sp
import com.bitchat.android.R

private const val KASPA_INLINE_ID = "kaspa_coin"
private val KASPA_TOKEN_REGEX = Regex("\\\$KAS|\\\$K\\b")

/** Appends [text] to an [AnnotatedString.Builder], replacing `$KAS` / `$K` with the inline coin token. */
fun AnnotatedString.Builder.appendKaspaInline(text: String) {
    val matches = KASPA_TOKEN_REGEX.findAll(text).toList()
    if (matches.isEmpty()) {
        append(text)
        return
    }
    var cursor = 0
    for (match in matches) {
        if (match.range.first > cursor) {
            append(text.substring(cursor, match.range.first))
        }
        appendInlineContent(KASPA_INLINE_ID, "KAS")
        cursor = match.range.last + 1
    }
    if (cursor < text.length) {
        append(text.substring(cursor))
    }
}

/** Returns the [InlineTextContent] map for [appendKaspaInline] sized proportionally to [fontSize]. */
fun kaspaInlineContent(fontSize: TextUnit): Map<String, InlineTextContent> {
    val fontSp = if (fontSize.isSpecified) fontSize else 14.sp
    val iconSp = fontSp * 1.18f
    return mapOf(
        KASPA_INLINE_ID to InlineTextContent(
            Placeholder(
                width = iconSp,
                height = iconSp,
                placeholderVerticalAlign = PlaceholderVerticalAlign.TextCenter
            )
        ) {
            Image(
                painter = painterResource(R.drawable.ic_kaspa_coin),
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize()
            )
        }
    )
}

/** Circular brushed-silver Kaspa coin icon. */
@Composable
fun KaspaCoinIcon(
    size: Dp,
    contentDescription: String? = null,
    alpha: Float = 1f,
    modifier: Modifier = Modifier
) {
    Image(
        painter = painterResource(R.drawable.ic_kaspa_coin),
        contentDescription = contentDescription,
        contentScale = ContentScale.Fit,
        alpha = alpha,
        modifier = modifier.size(size)
    )
}

/**
 * Renders [text] with every `$KAS` (or `$K`) token replaced inline by [KaspaCoinIcon]
 * sized proportionally to [style]'s font size. Falls back to plain [Text] when no token
 * is present.
 */
@Composable
fun KaspaInlineText(
    text: String,
    modifier: Modifier = Modifier,
    style: TextStyle = LocalTextStyle.current,
    color: Color = Color.Unspecified,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Clip,
    textAlign: TextAlign? = null
) {
    val matches = KASPA_TOKEN_REGEX.findAll(text).toList()
    if (matches.isEmpty()) {
        Text(
            text = text,
            modifier = modifier,
            style = style,
            color = color,
            maxLines = maxLines,
            overflow = overflow,
            textAlign = textAlign
        )
        return
    }
    val annotated = buildAnnotatedString { appendKaspaInline(text) }
    val inlineContent = kaspaInlineContent(style.fontSize)
    Text(
        text = annotated,
        inlineContent = inlineContent,
        modifier = modifier,
        style = style,
        color = color,
        maxLines = maxLines,
        overflow = overflow,
        textAlign = textAlign
    )
}
