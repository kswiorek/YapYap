package org.yapyap.gui.screens.shell

import androidx.compose.animation.core.animate
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import org.yapyap.protocol.RoomId
import kotlin.math.abs
import kotlin.math.roundToInt

/** A swipe let go at this speed goes on the way it was moving; a slower one to the nearer side. */
internal val FLING_PER_SECOND = 500.dp

/** Where the open chat of the Compact shell stands over its list while a finger moves it ([SwipedChat]). */
@Stable
internal class ChatSwipeState {
    /** How far the chat is off to the right, as a share of the window's width: 0 covers the list, 1 uncovers it. */
    var away by mutableFloatStateOf(0f)

    /** The room the swipe moves, from its first movement until the chat has settled. */
    var moved by mutableStateOf<RoomId?>(null)

    /** How far the finger went to the right on the list, which opens the menu; null once it did, and for another swipe. */
    internal var menuPull: Float? = null

    /** Brings a chat that was let go to its place; a new touch takes it over. */
    internal var settling: Job? = null

    /** Whether the chat covers its list and stands still. */
    val settled: Boolean by derivedStateOf { moved == null }

    /** Whether the chat is the one of the two that shows most of itself. */
    val mostlyChat: Boolean by derivedStateOf { away < 0.5f }
}

/** How far a swipe on the list goes before the menu opens. */
private val MENU_PULL = 32.dp

/** Whether what was let go at [away] (1 is gone) goes, at a [velocity] towards there; [fling] is a fast one. */
internal fun swipeLeaves(away: Float, velocity: Float, fling: Float): Boolean =
    if (abs(velocity) >= fling) velocity > 0 else away >= 0.5f

/**
 * The [chat] of the room [open] over its [list] in the Compact shell, or the list alone when [open] is null. A swipe to
 * the right moves the chat away and [onLeave] closes it; one to the left on the list calls [onOpen] for [last], the
 * room last left there, and brings its chat in, and one to the right there calls [onMenu]. [enabled] is off where nothing may be swiped.
 */
@Composable
internal fun SwipedChat(
    state: ChatSwipeState,
    open: RoomId?,
    last: RoomId?,
    enabled: Boolean,
    onOpen: (RoomId) -> Unit,
    onLeave: () -> Unit,
    onMenu: () -> Unit,
    list: @Composable () -> Unit,
    chat: @Composable () -> Unit,
    modifier: Modifier = Modifier,
) {
    val focus = LocalFocusManager.current
    // Another room opened in the middle of a swipe (a tapped notification): it is not the one being moved.
    LaunchedEffect(open) {
        if (open != null && state.moved != null && state.moved != open) {
            state.moved = null
            state.away = 0f
        }
    }
    BoxWithConstraints(modifier) {
        val width = constraints.maxWidth.toFloat()
        val fling = with(LocalDensity.current) { FLING_PER_SECOND.toPx() } / width
        val menuPull = with(LocalDensity.current) { MENU_PULL.toPx() }
        val drag = rememberDraggableState { delta ->
            if (state.moved == null) {
                if (open != null) {
                    if (delta <= 0) return@rememberDraggableState
                    state.away = 0f
                    state.moved = open
                } else {
                    val pull = state.menuPull ?: return@rememberDraggableState
                    if (pull + delta >= 0) {
                        state.menuPull = (pull + delta).takeIf { it < menuPull }
                        if (state.menuPull == null) onMenu()
                        return@rememberDraggableState
                    }
                    if (last == null) return@rememberDraggableState
                    state.away = 1f
                    state.moved = last
                    onOpen(last)
                }
                // The keyboard would cover the list.
                focus.clearFocus()
            }
            state.away = (state.away + delta / width).coerceIn(0f, 1f)
        }
        Box(
            Modifier.fillMaxSize().draggable(
                drag,
                Orientation.Horizontal,
                enabled = enabled,
                onDragStarted = {
                    state.settling?.cancel()
                    state.menuPull = 0f
                },
                onDragStopped = { velocity ->
                    val room = state.moved ?: return@draggable
                    state.settling = coroutineContext.job
                    val speed = velocity / width
                    val leaves = swipeLeaves(state.away, speed, fling)
                    animate(state.away, if (leaves) 1f else 0f, speed) { value, _ ->
                        if (state.moved == room) state.away = value.coerceIn(0f, 1f)
                    }
                    if (state.moved == room) {
                        if (leaves) onLeave()
                        state.moved = null
                        state.away = 0f
                    }
                },
            ),
        ) {
            if (open == null || state.moved != null) list()
            if (open != null) {
                Box(Modifier.fillMaxSize().offset { IntOffset((state.away * width).roundToInt(), 0) }) { chat() }
            }
        }
    }
}
