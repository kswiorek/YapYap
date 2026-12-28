package org.yapyap.gui.screens.shell

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

/** Whether the controls over a video show, for a pointer: from each of its moves over the video, for a while. */
@Stable
internal class PointerControls {
    var shown by mutableStateOf(false)
        private set

    /** A button is down, so a slow drag does not lose its slider. */
    private var pressed by mutableStateOf(false)
    private var wakes by mutableIntStateOf(0)

    /** The pointer rests on the controls, which then stay. */
    var resting by mutableStateOf(false)

    fun wake() {
        shown = true
        wakes++
    }

    /** Hides them [CONTROLS_SHOWN] after the last move, until cancelled. */
    suspend fun hideWhenStill() {
        snapshotFlow { Triple(wakes, pressed, resting) }.collectLatest { (_, pressed, resting) ->
            if (pressed || resting) return@collectLatest
            delay(CONTROLS_SHOWN)
            shown = false
        }
    }

    /** The video the pointer is watched over. */
    fun watch(): Modifier = Modifier.pointerInput(this) {
        var last: Offset? = null
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                pressed = event.changes.any { it.pressed }
                if (event.type == PointerEventType.Exit) {
                    last = null
                    if (!pressed) shown = false
                    continue
                }
                // Compose repeats an event at the same place when the layout under the pointer changes, as it does when the
                // controls go: only a real move brings them back.
                val position = event.changes.first().position
                if (position != last || event.type == PointerEventType.Press) wake()
                last = position
            }
        }
    }
}

@Composable
internal fun rememberPointerControls(): PointerControls {
    val controls = remember { PointerControls() }
    LaunchedEffect(controls) { controls.hideWhenStill() }
    return controls
}
