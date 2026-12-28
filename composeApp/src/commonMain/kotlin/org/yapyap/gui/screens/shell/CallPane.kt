package org.yapyap.gui.screens.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.BackPressHandler
import org.yapyap.gui.components.LocalWidthClass
import org.yapyap.gui.components.PanelResizeHandle
import org.yapyap.gui.components.WidthClass
import org.yapyap.gui.media.LocalStreamWindows
import org.yapyap.gui.platform.LocalFullScreen
import org.yapyap.gui.prefs.LocalUiPreferences
import org.yapyap.gui.state.CallLayout
import org.yapyap.gui.state.CallPlacement
import org.yapyap.gui.state.CallRoom
import org.yapyap.gui.state.RoomListItem
import org.yapyap.gui.state.roomKey
import org.yapyap.gui.state.splitCallWidth
import org.yapyap.gui.state.splitFits
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.call_join
import yapyap.composeapp.generated.resources.call_join_here
import yapyap.composeapp.generated.resources.call_return

/** Where the user moved the open room's call view; starts over with another room, and as this device joins or leaves. */
@Stable
internal class CallPaneState {
    /** Where the call and its chat do not fit beside each other the call shows first, until the user goes to the chat. */
    var chatAsked by mutableStateOf(false)

    /** The call view covers the whole window. */
    var whole by mutableStateOf(false)

    /** The large video has the phone's whole screen. */
    var fullscreen by mutableStateOf(false)
}

/**
 * The open room: its [chat], its [call], or both beside each other with a border to drag, in a pane of [width]. While the
 * call has the window ([callWhole]) it is drawn over this, and its place here stays empty.
 */
@Composable
internal fun RoomWithCall(
    placement: CallPlacement,
    width: Dp,
    state: CallPaneState,
    callWhole: Boolean,
    call: @Composable () -> Unit,
    chat: @Composable () -> Unit,
) {
    when (placement) {
        CallPlacement.NONE, CallPlacement.BAR -> chat()
        CallPlacement.FULL -> if (!callWhole) call()
        CallPlacement.SPLIT -> {
            val controller = LocalUiPreferences.current
            val prefs by controller.prefs.collectAsState()
            var dragged by remember { mutableStateOf<Dp?>(null) }
            val callWidth = dragged ?: splitCallWidth(width.value, prefs.appearance.callShare).dp
            Row(Modifier.fillMaxSize()) {
                Box(Modifier.weight(1f).fillMaxHeight()) { chat() }
                PanelResizeHandle(
                    onDrag = { delta -> dragged = splitCallWidth(width.value, (callWidth - delta) / width).dp },
                    onDragStopped = {
                        dragged?.let { now ->
                            controller.update { it.copy(appearance = it.appearance.copy(callShare = now / width)) }
                        }
                        dragged = null
                    },
                )
                Box(Modifier.width(callWidth).fillMaxHeight()) { if (!callWhole) call() }
            }
        }
    }
    // Composed after the shell's: from a call that covers its chat, back goes to the chat first. A call over the whole
    // window has a handler of its own, which this one would beat when a turn of the phone composes it anew.
    BackPressHandler(enabled = placement == CallPlacement.FULL && !callWhole && !splitFits(width.value)) {
        state.chatAsked = true
    }
}

/** [item]'s call in a pane of [width], or over the whole window. [onBack] returns to the room list from a stacked chat. */
@Composable
internal fun CallPane(
    calls: ShellCalls,
    item: RoomListItem,
    state: CallPaneState,
    placement: CallPlacement,
    width: Dp,
    onBack: (() -> Unit)?,
    modifier: Modifier,
) {
    val roomId = item.details.roomId
    val controller = calls.controller
    val prefs = LocalUiPreferences.current
    val compact = LocalWidthClass.current == WidthClass.Compact
    val besideFits = splitFits(width.value)
    CallView(
        shown = calls.shown(item),
        people = calls.people,
        videos = calls.videos,
        screens = calls.screens,
        videoActions = CallVideoActions(
            onFocus = controller::toggleFocus,
            onPopOut = if (LocalStreamWindows.current != null) controller::popOut else null,
            onBringBack = controller::bringBack,
        ),
        actions = CallActions(
            join = { controller.join(roomId) },
            leave = controller::leave,
            mute = controller::toggleMute,
            deafen = controller::toggleDeafen,
            camera = if (calls.cameras) controller::toggleCamera else null,
        ),
        outputControl = calls.outputControl,
        layout = CallViewLayout(
            onBack = when {
                state.whole -> null
                !besideFits -> ({ state.chatAsked = true })
                placement == CallPlacement.FULL -> onBack
                else -> null
            },
            onToggleSplit = if (!besideFits || state.whole) {
                null
            } else {
                {
                    val next = if (placement == CallPlacement.SPLIT) CallLayout.FULL else CallLayout.SPLIT
                    prefs.update { it.copy(callLayouts = it.callLayouts + (roomKey(roomId) to next)) }
                }
            },
            split = placement == CallPlacement.SPLIT,
            onToggleWhole = if (compact) null else ({ state.whole = !state.whole }),
            whole = state.whole,
            onToggleFullscreen = if (LocalFullScreen.current != null) {
                { state.fullscreen = !state.fullscreen }
            } else {
                null
            },
            fullscreen = state.fullscreen,
        ),
        modifier = modifier,
    )
}

/** The slim bar over the chat of [item]: back to the call's view where the room has one, else joins the call. */
@Composable
internal fun RoomCallBar(calls: ShellCalls, item: RoomListItem, room: CallRoom, onReturn: () -> Unit) {
    val shown = calls.shown(item)
    val join: (() -> Unit)? = { calls.controller.join(item.details.roomId); Unit }.takeUnless { LocalReadOnly.current }
    val (label, action) = when {
        room.viewed -> Res.string.call_return to onReturn
        shown.onOtherDevice(calls.people.localId) -> Res.string.call_join_here to join
        else -> Res.string.call_join to join
    }
    CallRoomBar(shown, calls.people, stringResource(label), action)
}
