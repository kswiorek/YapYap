package org.yapyap.gui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.yapyap.gui.theme.yapColors

/**
 * A clickable icon with button semantics; [contentDescription] is read by screen readers and shown
 * as the tooltip, on hover or a long press, since the icon has no visible label.
 */
@Composable
fun YapIconButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = 18.dp,
    tint: Color = yapColors.iconDefault,
    padding: Dp = 6.dp,
    enabled: Boolean = true,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val shownTint = if (hovered && tint == yapColors.iconDefault) yapColors.iconHover else tint
    YapTooltip(contentDescription, modifier) {
        Box(
            Modifier.yapTouchTarget().clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick
            )
                .padding(padding),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                icon,
                contentDescription,
                Modifier.size(size),
                if (enabled) shownTint else shownTint.copy(alpha = 0.4f)
            )
        }
    }
}
