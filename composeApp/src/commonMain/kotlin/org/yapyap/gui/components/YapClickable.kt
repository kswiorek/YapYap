package org.yapyap.gui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.semantics.Role
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors

/** The corners of a highlighted row. */
val YapRowShape: Shape = RoundedCornerShape(YapRadius.sm)

/** The corners of a highlighted text link or small button. */
val YapLinkShape: Shape = RoundedCornerShape(YapRadius.xs)

/**
 * The app's click target: clipped to [shape], it lights up under the pointer and more while pressed or [selected], over
 * its [resting] colour. Size and outer padding go before it, inner padding after it. Pass [interactionSource] to follow
 * the hover outside.
 */
@Composable
fun Modifier.yapClickable(
    shape: Shape = YapRowShape,
    selected: Boolean = false,
    enabled: Boolean = true,
    role: Role? = null,
    resting: Color = Color.Transparent,
    interactionSource: MutableInteractionSource? = null,
    onClick: () -> Unit,
): Modifier {
    val colors = yapColors
    val interaction = interactionSource ?: remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val pressed by interaction.collectIsPressedAsState()
    val background = when {
        selected || pressed -> colors.modActive
        hovered -> colors.modHover
        else -> resting
    }
    return clip(shape).background(background)
        .clickable(interactionSource = interaction, indication = null, enabled = enabled, role = role, onClick = onClick)
}
