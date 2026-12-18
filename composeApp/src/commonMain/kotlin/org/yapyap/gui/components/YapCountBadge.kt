package org.yapyap.gui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType

/** The largest count a badge spells out; more reads as this with a plus. */
private const val COUNT_BADGE_CAP = 99

/** A count badge's size: [Standard] overlays a rail icon; [Small] fits beside a label or on the bottom bar. */
enum class YapCountBadgeSize(val minSize: Dp, val horizontalPadding: Dp) {
    Standard(20.dp, 4.dp),
    Small(16.dp, 4.dp),
}

/** The danger count badge: a capped number in a circle, optionally ringed in [ring] where it overlaps an icon. */
@Composable
fun YapCountBadge(
    count: Int,
    modifier: Modifier = Modifier,
    size: YapCountBadgeSize = YapCountBadgeSize.Standard,
    ring: Dp = 0.dp,
) {
    val colors = yapColors
    Box(
        modifier.defaultMinSize(minWidth = size.minSize, minHeight = size.minSize)
            .clip(CircleShape).background(colors.danger)
            .then(if (ring > 0.dp) Modifier.border(ring, colors.bgApp, CircleShape) else Modifier)
            .padding(horizontal = size.horizontalPadding),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            if (count > COUNT_BADGE_CAP) "$COUNT_BADGE_CAP+" else count.toString(),
            style = yapType.bodyXs.copy(color = colors.textStrong),
            maxLines = 1,
        )
    }
}
