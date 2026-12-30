package org.yapyap.gui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.GenericShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import org.yapyap.gui.media.LocalYapImageLoader
import org.yapyap.gui.state.rememberProfileView
import org.yapyap.gui.theme.yapColors
import org.yapyap.orchestrator.file.FileSource
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.ShownStatus

/**
 * An account's avatar: its profile image once that file is held on this device, otherwise a
 * deterministic gradient with initials. 40 dp default; [StatusAvatar] is the one with a status dot.
 */
@Composable
fun YapAvatar(
    accountId: AccountId,
    displayName: String,
    modifier: Modifier = Modifier,
    size: Dp = 40.dp,
) {
    YapAvatarImage(accountId, displayName, rememberProfileView(accountId)?.avatar, modifier, size)
}

/** An account's avatar with its [status] as a dot of [dotSize] on the corner; null while it is not known. */
@Composable
fun StatusAvatar(
    accountId: AccountId,
    displayName: String,
    status: ShownStatus?,
    size: Dp,
    dotSize: Dp,
    modifier: Modifier = Modifier,
) {
    Box(modifier) {
        YapAvatar(accountId, displayName, size = size)
        StatusDot(status, Modifier.align(Alignment.BottomEnd), dotSize)
    }
}

/** The avatar drawn from [image] (a local picture, decoded no larger than the avatar), or from initials when it is null. */
@Composable
fun YapAvatarImage(
    accountId: AccountId,
    displayName: String,
    image: FileSource?,
    modifier: Modifier = Modifier,
    size: Dp = 40.dp,
) {
    val (c1, c2) = remember(accountId) { gradientFor(accountId.id) }
    val initials = remember(displayName) { initialsOf(displayName) }
    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(Brush.linearGradient(listOf(c1, c2))),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            initials,
            style = TextStyle(
                color = Color.White,
                fontSize = (size.value * 0.38f).sp,
                fontWeight = FontWeight.SemiBold,
            ),
        )
        if (image != null) {
            AsyncImage(
                model = image,
                contentDescription = displayName,
                imageLoader = LocalYapImageLoader.current,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

/** What an account is shown as: a dot, away also by its shape, a moon; a ring while [status] is not known. */
@Composable
fun StatusDot(
    status: ShownStatus?,
    modifier: Modifier = Modifier,
    size: Dp = 12.dp,
) {
    val colors = yapColors
    val look = when (status) {
        ShownStatus.ONLINE -> Modifier.clip(CircleShape).background(colors.statusOnline)
        ShownStatus.AWAY -> Modifier.clip(MoonShape).background(colors.statusIdle)
        ShownStatus.OFFLINE -> Modifier.clip(CircleShape).background(colors.statusOffline)
        null -> Modifier.clip(CircleShape).background(circleRingBrush(colors.statusOffline))
    }
    Box(modifier.size(size).then(look))
}

/** A circle with a smaller one cut out of its upper left. */
private val MoonShape = GenericShape { size, _ ->
    val whole = Path().apply { addOval(Rect(Offset.Zero, size)) }
    val cut = Path().apply { addOval(Rect(Offset(-size.width * 0.2f, -size.height * 0.2f), size * 0.75f)) }
    op(whole, cut, PathOperation.Difference)
}

private fun circleRingBrush(color: Color): Brush = Brush.radialGradient(
    0.0f to color.copy(alpha = 0f),
    0.55f to color.copy(alpha = 0f),
    0.6f to color,
    1.0f to color,
)

/** Two-stop gradient pairs (ARGB) a generated avatar picks from by a hash of its seed. */
private val avatarPalette: List<Pair<Long, Long>> = listOf(
    0xFFFF4A74 to 0xFF9B5CF6,
    0xFF3BA55D to 0xFF2D7D46,
    0xFFED4245 to 0xFF9B2C2C,
    0xFFFEA02A to 0xFFC26E0A,
    0xFF57F287 to 0xFF1F8A4C,
    0xFF1ABC9C to 0xFF0E7461,
    0xFF3498DB to 0xFF1D5F8A,
    0xFFE91E63 to 0xFF8E1240,
)

/** The gradient a generated icon of [seed] is painted with. */
fun gradientFor(seed: String): Pair<Color, Color> {
    val idx = (seed.fold(0) { acc, c -> acc * 31 + c.code } and 0x7FFFFFFF) % avatarPalette.size
    val (a, b) = avatarPalette[idx]
    return Color(a) to Color(b)
}

/** The first letters of the first two words of [name]; "?" when it has none. */
fun initialsOf(name: String): String {
    val parts = name.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (parts.isEmpty()) return "?"
    val first = parts.first().first().uppercaseChar()
    val second = if (parts.size > 1) parts[1].first().uppercaseChar().toString() else ""
    return "$first$second"
}

