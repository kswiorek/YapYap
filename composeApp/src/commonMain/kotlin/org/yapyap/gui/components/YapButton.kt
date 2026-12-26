package org.yapyap.gui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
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

enum class YapButtonVariant {
    Primary, Secondary, Danger, Ghost;

    @Composable
    internal fun fill(hovered: Boolean, pressed: Boolean): Color {
        val colors = yapColors
        return when (this) {
            Primary -> when {
                pressed -> colors.brandActive
                hovered -> colors.brandHover
                else -> colors.brand
            }

            Secondary -> when {
                pressed -> colors.modActive
                hovered -> colors.modHover
                else -> colors.modSubtle
            }

            Danger -> when {
                pressed || hovered -> colors.dangerHover
                else -> colors.danger
            }

            Ghost -> when {
                pressed -> colors.modActive
                hovered -> colors.modHover
                else -> Color.Transparent
            }
        }
    }

    @Composable
    internal fun content(): Color = when (this) {
        Primary -> yapColors.onBrand
        Secondary, Danger -> yapColors.textStrong
        Ghost -> yapColors.textSubtle
    }
}

@Composable
fun YapButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    variant: YapButtonVariant = YapButtonVariant.Primary,
    enabled: Boolean = true,
    contentPadding: PaddingValues = PaddingValues(horizontal = 16.dp, vertical = 0.dp),
    /** Dense inline-row action (settings rows, member lists): 28 dp, smaller type. */
    compact: Boolean = false,
    /** Optional leading icon naming the action; the text stays for clarity. */
    icon: ImageVector? = null,
    /** An action in flight: a spinner replaces the icon and the button ignores clicks, looking disabled. */
    loading: Boolean = false,
) {
    val colors = yapColors
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val pressed by interaction.collectIsPressedAsState()
    val bg = variant.fill(hovered, pressed)
    val fg = variant.content().let { if (enabled) it else it.copy(alpha = it.alpha / 2) }
    Box(
        modifier = modifier
            .yapTouchTarget()
            .clip(RoundedCornerShape(YapRadius.sm))
            .background(bg.copy(alpha = if (enabled) bg.alpha else bg.alpha / 2))
            .border(1.dp, colors.buttonOutline, RoundedCornerShape(YapRadius.sm))
            .clickable(interactionSource = interaction, indication = null, enabled = enabled && !loading) { onClick() }
            .padding(if (compact) PaddingValues(horizontal = 10.dp, vertical = 4.dp) else contentPadding)
            .defaultMinSize(minHeight = if (compact) 28.dp else 38.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val iconSize = if (compact) 12.dp else 14.dp
            if (loading) {
                CircularProgressIndicator(Modifier.size(iconSize), color = fg, strokeWidth = 2.dp)
                Spacer(Modifier.width(if (compact) 6.dp else 8.dp))
            } else if (icon != null) {
                Icon(icon, null, Modifier.size(iconSize), fg)
                Spacer(Modifier.width(if (compact) 6.dp else 8.dp))
            }
            BasicText(
                text,
                style = (if (compact) yapType.bodySmMedium else yapType.bodyMdMedium).copy(color = fg),
                maxLines = 1,
            )
        }
    }
}

/**
 * A compact [YapButton] of an icon alone, as high as one with text; [contentDescription] names it in its tooltip, on
 * hover or a long-press, and to screen readers.
 */
@Composable
fun YapFilledIconButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    variant: YapButtonVariant = YapButtonVariant.Secondary,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val pressed by interaction.collectIsPressedAsState()
    YapTooltip(contentDescription, modifier) {
        Box(
            Modifier.yapTouchTarget()
                .clip(RoundedCornerShape(YapRadius.sm))
                .background(variant.fill(hovered, pressed))
                .border(1.dp, yapColors.buttonOutline, RoundedCornerShape(YapRadius.sm))
                .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick)
                .defaultMinSize(minWidth = 36.dp, minHeight = 36.dp),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, contentDescription, Modifier.size(14.dp), variant.content())
        }
    }
}
