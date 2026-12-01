package org.yapyap.gui.screens.shell

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.delay
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** How long a row that comes back into a list keeps its last height while its content loads. */
val ROW_HEIGHT_HOLD: Duration = 1500.milliseconds

/** The last settled height of each row of one list, by row key, with the width it was measured at. */
class RowHeights {
    internal val sizes = HashMap<Any, IntSize>()
}

/**
 * Keeps a list row from shrinking while its content loads. A lazy list drops a row that scrolls
 * out and composes it afresh when it scrolls back. Anything the row loads on its own (an image or
 * a GIF's first frame, a video's poster, a link preview, a file's state) then starts small and
 * grows under the scroll, and the list jumps and pulls back at the edge of the view.
 *
 * For [hold] after the row is composed, it keeps the last height it had at this width in
 * [heights], until its content is at least that tall again; then it follows the content. A row
 * seen for the first time has nothing to keep, and a row whose content stays shorter shrinks
 * once [hold] is over.
 */
@Composable
fun Modifier.holdRowHeight(key: Any, heights: RowHeights, hold: Duration = ROW_HEIGHT_HOLD): Modifier {
    val state = remember(key) { HoldState() }
    LaunchedEffect(key) {
        delay(hold)
        state.active = false
    }
    return layout { measurable, constraints ->
        val placeable = measurable.measure(constraints)
        val last = heights.sizes[key]
        // Reading `active` here re-measures the row when the hold ends.
        val holding = state.active && !state.caughtUp && last != null &&
                last.width == placeable.width && last.height > placeable.height
        if (holding) {
            val height = last.height.coerceIn(constraints.minHeight, constraints.maxHeight)
            layout(placeable.width, height) { placeable.place(0, 0) }
        } else {
            if (last != null && placeable.height >= last.height) state.caughtUp = true
            heights.sizes[key] = IntSize(placeable.width, placeable.height)
            layout(placeable.width, placeable.height) { placeable.place(0, 0) }
        }
    }
}

private class HoldState {
    var active by mutableStateOf(true)

    /** The content reached its last height: from then on the row follows it, even if it shrinks. */
    var caughtUp = false
}
