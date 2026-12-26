package org.yapyap.gui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType

/**
 * A hover/focus tooltip naming [content]'s action. [text] is required: this wrapper exists for
 * icon-only and unlabelled controls, where the tooltip is the only visible name. [modifier] is the
 * anchor's modifier, so alignment and sizing apply to the tooltip-wrapped control, not its inside.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun YapTooltip(
    text: String,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    // TooltipBox gives its modifier to a child of its own layout, where a parent's align or weight has no effect.
    Box(modifier, propagateMinConstraints = true) {
        TooltipBox(
            positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
            tooltip = {
                Box(
                    Modifier.widthIn(max = 280.dp)
                        .clip(RoundedCornerShape(YapRadius.xs))
                        .background(yapColors.bgSurfaceHighest)
                        .border(1.dp, yapColors.borderStrong, RoundedCornerShape(YapRadius.xs))
                        .padding(horizontal = 8.dp, vertical = 5.dp),
                ) {
                    BasicText(text, style = yapType.bodyXs.copy(color = yapColors.textDefault))
                }
            },
            state = rememberTooltipState(isPersistent = false),
        ) {
            content()
        }
    }
}
