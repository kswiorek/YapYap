package org.yapyap.gui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import org.yapyap.gui.theme.yapColors
import kotlin.math.roundToInt

/** The tallest a sheet grows, as a share of the window's height; the scrim stays visible above it. */
private const val MAX_HEIGHT_FRACTION = 0.85f

/** The widest a sheet grows; on a wider window (a tablet's long-press menu) it is centred. */
private val MAX_WIDTH = 640.dp

/** A drag of the grab handle this far down, or a fling, dismisses the sheet; a shorter one springs back. */
private val DISMISS_DRAG = 96.dp
private const val DISMISS_FLING_DP_PER_SECOND = 1200f
private const val HANDLE_ALPHA = 0.5f

/**
 * A sheet that rises from the bottom of the window over a [ScrimOverlay] (the Compact shell's member list, profile and
 * account sheets, the message sheet on touch, the emoji sheet): full width up to [MAX_WIDTH], as tall as its
 * [content] up to [MAX_HEIGHT_FRACTION] of the window, under a grab handle. A scrim tap, Esc, a back event or
 * dragging the handle down dismisses it.
 */
@Composable
fun YapBottomSheet(onDismiss: () -> Unit, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val colors = yapColors
    val shown = remember { MutableTransitionState(false).apply { targetState = true } }
    var dragged by remember { mutableFloatStateOf(0f) }
    val density = LocalDensity.current
    val dismissDrag = with(density) { DISMISS_DRAG.toPx() }
    val dismissFling = with(density) { DISMISS_FLING_DP_PER_SECOND.dp.toPx() }
    ScrimOverlay(onDismiss = onDismiss) {
        BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
            val maxSheetHeight = maxHeight * MAX_HEIGHT_FRACTION
            AnimatedVisibility(shown, enter = slideInVertically { it }) {
                Column(
                    modifier.widthIn(max = MAX_WIDTH).fillMaxWidth()
                        .heightIn(max = maxSheetHeight)
                        .offset { IntOffset(0, dragged.roundToInt()) }
                        .clip(RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp))
                        .background(colors.bgApp)
                        // Swallows clicks: the scrim beneath would take them as a dismissal.
                        .clickable(interactionSource = null, indication = null) { },
                ) {
                    Box(
                        Modifier.fillMaxWidth().height(24.dp).draggable(
                            orientation = Orientation.Vertical,
                            state = rememberDraggableState { delta -> dragged = (dragged + delta).coerceAtLeast(0f) },
                            onDragStopped = { velocity ->
                                if (dragged > dismissDrag || velocity > dismissFling) onDismiss() else dragged = 0f
                            },
                        ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            Modifier.size(width = 36.dp, height = 4.dp)
                                .clip(CircleShape)
                                .background(colors.textMuted.copy(alpha = HANDLE_ALPHA)),
                        )
                    }
                    content()
                }
            }
        }
    }
}
