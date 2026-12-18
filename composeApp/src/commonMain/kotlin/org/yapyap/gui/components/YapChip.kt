package org.yapyap.gui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(label, style = yapType.bodyXsMedium.copy(color = colors.textStrong), maxLines = 1)
        if (count > 0) {
            Box(
                Modifier.padding(start = 6.dp)
                    .defaultMinSize(minWidth = 16.dp, minHeight = 16.dp)
                    .clip(CircleShape)
                    .background(if (selected) colors.textStrong else colors.danger)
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

/** A row of [YapChip]s choosing one value of [options] (label to value). */
@Composable
fun <T> YapChipChoice(
    options: List<Pair<String, T>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        options.forEach { (label, value) -> YapChip(label, value == selected, { onSelect(value) }) }
    }
}
