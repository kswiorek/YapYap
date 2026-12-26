package org.yapyap.gui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.yapyap.gui.theme.yapColors

/**
 * The gutter between two side-by-side panes, dragged sideways to resize them. It reports each move as
 * [onDrag] (positive to the right) and the release as [onDragStopped]; a brand line marks it while
 * hovered or dragged.
 */
@Composable
fun PanelResizeHandle(
    onDrag: (Dp) -> Unit,
    onDragStopped: () -> Unit,
    modifier: Modifier = Modifier,
    /** The gutter's own colour; transparent where the handle lies over a pane's edge. */
    background: Color = yapColors.bgApp,
) {
    val colors = yapColors
    val density = LocalDensity.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val dragged by interaction.collectIsDraggedAsState()
    val currentOnDrag by rememberUpdatedState(onDrag)
    val currentOnStopped by rememberUpdatedState(onDragStopped)
    val state = rememberDraggableState { delta -> currentOnDrag(with(density) { delta.toDp() }) }
    Box(
        modifier.width(8.dp).fillMaxHeight().background(background)
            .hoverable(interaction)
            .pointerHoverIcon(HorizontalResizePointerIcon)
            .draggable(
                state,
                Orientation.Horizontal,
                interactionSource = interaction,
                onDragStopped = { currentOnStopped() },
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (hovered || dragged) Box(Modifier.width(2.dp).fillMaxHeight().background(colors.brand))
    }
}
