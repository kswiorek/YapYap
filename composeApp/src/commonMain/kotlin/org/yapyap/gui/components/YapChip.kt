package org.yapyap.gui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType

/** A selectable chip: brand-filled when [selected]; a [count] above zero shows as a pill after the label. */
@Composable
fun YapChip(label: String, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier, count: Int = 0) {
    val colors = yapColors
    Row(
        modifier.yapTouchTarget()
            .clip(RoundedCornerShape(YapRadius.sm))
            .background(if (selected) colors.brand else colors.modSubtle)
            .clickable(role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val text = if (selected) colors.onBrand else colors.textStrong
        BasicText(label, style = yapType.bodySmMedium.copy(color = text), maxLines = 1)
        if (count > 0) {
            Box(
                Modifier.padding(start = 6.dp)
                    .defaultMinSize(minWidth = 16.dp, minHeight = 16.dp)
                    .clip(CircleShape)
                    .background(if (selected) colors.onBrand else colors.danger)
                    .padding(horizontal = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                BasicText(
                    if (count > CHIP_COUNT_CAP) "$CHIP_COUNT_CAP+" else count.toString(),
                    style = yapType.bodyXsMedium.copy(color = if (selected) colors.brand else colors.textStrong),
                )
            }
        }
    }
}

/** The largest count a chip spells out; more reads as this with a plus. */
private const val CHIP_COUNT_CAP = 99

/** A row of [YapChip]s choosing one value of [options] (label to value); wraps to the next line on narrow panes. */
@Composable
fun <T> YapChipChoice(
    options: List<Pair<String, T>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
) {
    FlowRow(
        modifier,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        options.forEach { (label, value) -> YapChip(label, value == selected, { onSelect(value) }) }
    }
}

/**
 * A tab with an optional leading [icon], an optional count [badge] and an underline when [selected], the shared
 * shape of the Compact inbox and friends home. The touch target keeps its 48 dp height while the underline stays at
 * the bottom edge of the row.
 */
@Composable
fun YapTab(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    iconTint: Color? = null,
    badge: Int = 0,
) {
    val colors = yapColors
    Box(
        modifier.yapTouchTarget()
            .clip(RoundedCornerShape(YapRadius.sm))
            .clickable(role = Role.Tab, onClick = onClick),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Row(
                Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (icon != null) {
                    Icon(
                        icon,
                        null,
                        Modifier.size(12.dp),
                        iconTint ?: if (selected) colors.textStrong else colors.textMuted,
                    )
                    Spacer(Modifier.width(6.dp))
                }
                BasicText(
                    label,
                    style = yapType.bodySmMedium.copy(color = if (selected) colors.textStrong else colors.textMuted),
                    modifier = Modifier.padding(vertical = 6.dp),
                    maxLines = 1,
                )
                if (badge > 0) {
                    Spacer(Modifier.width(6.dp))
                    YapCountBadge(badge, size = YapCountBadgeSize.Small)
                }
            }
            Box(
                Modifier.height(2.dp).width(24.dp)
                    .background(if (selected) colors.brand else Color.Transparent),
            )
        }
    }
}
