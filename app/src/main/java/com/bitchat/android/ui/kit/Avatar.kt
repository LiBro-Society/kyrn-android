package com.bitchat.android.ui.kit

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bitchat.android.shell.InterFamily

/**
 * Round avatar. Without a picture it shows initials on a colour derived from [pubkey]
 * (same key, same colour, in both themes).
 *
 * [picture] is a slot for the loaded profile picture; it is drawn clipped to the circle on top of the
 * initials, so the initials show while it loads or if it fails.
 *
 * Decorative by default: put the person's name next to it. Common sizes: 32 (top bar),
 * 40, 46 (sheets), 48 (side menu), 64+ (profile).
 */
@Composable
fun Avatar(
    pubkey: String,
    name: String?,
    modifier: Modifier = Modifier,
    size: Dp = 40.dp,
    picture: (@Composable () -> Unit)? = null
) {
    val color = remember(pubkey) { Color(AvatarLogic.colorFor(pubkey)) }
    val initials = remember(name, pubkey) { AvatarLogic.initials(name, pubkey) }
    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(color)
            .clearAndSetSemantics { },
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = initials,
            color = Color(AvatarLogic.INITIALS_COLOR),
            fontFamily = InterFamily,
            fontWeight = FontWeight.Bold,
            fontSize = (size.value * 0.36f).sp,
            maxLines = 1
        )
        if (picture != null) picture()
    }
}
