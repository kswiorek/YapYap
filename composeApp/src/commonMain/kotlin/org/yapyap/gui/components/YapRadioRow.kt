package org.yapyap.gui.components

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Circle
import compose.icons.fontawesomeicons.solid.DotCircle
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.theme.yapColors
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.desc_not_selected
import yapyap.composeapp.generated.resources.desc_selected

/**
 * One choice in a list that picks one: the [content], then a radio mark showing [selected]. The row carries its own
 * highlight and tap target; the caller owns the selection.
 */
@Composable
fun YapRadioRow(
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable RowScope.() -> Unit,
) {
    val colors = yapColors
    Row(
        modifier.fillMaxWidth()
            .yapTouchTarget()
            .yapClickable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        content()
        Icon(
            if (selected) FontAwesomeIcons.Solid.DotCircle else FontAwesomeIcons.Solid.Circle,
            stringResource(if (selected) Res.string.desc_selected else Res.string.desc_not_selected),
            Modifier.size(20.dp),
            if (selected) colors.brand else colors.textSubtle,
        )
    }
}
