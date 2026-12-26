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
import androidx.compose.ui.unit.dp
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType

enum class YapButtonVariant { Primary, Secondary, Danger, Ghost }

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
    val bg = when (variant) {
        YapButtonVariant.Primary -> when {
            pressed -> colors.brandActive
            hovered -> colors.brandHover
            else -> colors.brand
        }

        YapButtonVariant.Secondary -> when {
            pressed -> colors.modActive
            hovered -> colors.modHover
            else -> colors.modSubtle
        }

        YapButtonVariant.Danger -> when {
            pressed || hovered -> colors.dangerHover
            else -> colors.danger
        }

        YapButtonVariant.Ghost -> when {
            pressed -> colors.modActive
            hovered -> colors.modHover
            else -> Color.Transparent
        }
    }
    val fg = when (variant) {
        YapButtonVariant.Primary -> colors.onBrand
        YapButtonVariant.Secondary, YapButtonVariant.Danger -> colors.textStrong
        YapButtonVariant.Ghost -> colors.textSubtle
    }.let { if (enabled) it else it.copy(alpha = it.alpha / 2) }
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
