package org.yapyap.gui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.yapyap.gui.theme.YapRadius

/** The vertical padding of a [PanelRow] and the gap between its leading slot and its content. */
enum class PanelRowDensity(val verticalPadding: Dp, val leadingGap: Dp) {
    Compact(6.dp, 8.dp),
    Comfortable(10.dp, 12.dp),
}

/**
 * One row of a side or right panel list: a [leading] slot (an avatar or a fallback icon), the [content] column beside
 * it, and a [trailing] slot at the end. Clickable when [onClick] is set.
 */
@Composable
fun PanelRow(
    onClick: (() -> Unit)?,
    leading: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    density: PanelRowDensity = PanelRowDensity.Comfortable,
    verticalAlignment: Alignment.Vertical = Alignment.CenterVertically,
    trailing: @Composable RowScope.() -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    Row(
        modifier.fillMaxWidth()
            .clip(RoundedCornerShape(YapRadius.sm))
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 8.dp, vertical = density.verticalPadding),
        verticalAlignment = verticalAlignment,
    ) {
        leading()
        Column(Modifier.weight(1f).padding(start = density.leadingGap), content = content)
        trailing()
    }
}
