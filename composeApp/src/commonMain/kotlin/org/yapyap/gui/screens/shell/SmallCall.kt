package org.yapyap.gui.screens.shell

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Expand
import compose.icons.fontawesomeicons.solid.PhoneSlash
import compose.icons.fontawesomeicons.solid.Times
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.LocalWidthClass
import org.yapyap.gui.components.WidthClass
import org.yapyap.gui.platform.OfferedPicture
import org.yapyap.gui.platform.PictureInPicture
import org.yapyap.gui.platform.touchInput
import org.yapyap.gui.state.CallTileOptions
import org.yapyap.gui.state.CallVideoKey
import org.yapyap.gui.state.SmallCallSpot
import org.yapyap.gui.state.TILE_SHAPE
import org.yapyap.gui.state.callTiles
import org.yapyap.gui.state.smallCallSize
import org.yapyap.gui.state.smallVideo
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.orchestrator.runtime.call.SelfCallState
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.call_leave
import yapyap.composeapp.generated.resources.call_return
import yapyap.composeapp.generated.resources.call_small_close
import kotlin.time.Duration.Companion.seconds

/** The small window's area in square dp: 320 x 180 for a usual video, and 224 x 126 on a Compact window. */
private const val SMALL_AREA = 320f * 180
private const val SMALL_AREA_COMPACT = 224f * 126

/** How far the small window stays from the app's edges. */
private val EDGE = 12.dp

/** How long the system's window waits for a video that went away, which a change of camera does for a moment. */
private val VIDEO_GAP = 5.seconds

/** What the small window's buttons do, in the app and in the system's window. */
class SmallCallActions(
    /** Back to the call's view. */
    val expand: () -> Unit,
    /** Hides the video; the call goes on. */
    val close: () -> Unit,
    val mute: () -> Unit,
    val leave: () -> Unit,
)

/** The call's video while the call's own view does not show: in the app's small window, or in the system's over other apps. */
internal class SmallCall(
    private val calls: ShellCalls,
    /** What shows; null while there is no video, or the user closed it. */
    val video: CallVideoKey?,
    /** The user closed it in this call. */
    val closed: Boolean,
    val reopen: () -> Unit,
    private val shapeState: MutableFloatState,
    val actions: SmallCallActions,
) {
    /** The video's width over its height. */
    val shape: Float get() = shapeState.floatValue

    @Composable
    fun Video(modifier: Modifier) = BareVideo(
        video = video?.let { videoFor(it, calls.current, calls.people.localId) },
        show = calls.videos.show,
        mirrored = video?.account == calls.people.localId && calls.videos.selfMirrored,
        modifier = modifier,
        turn = calls.videos.turnOf(video),
        onShape = { shapeState.floatValue = it },
    )
}

/** The small window of the current call; [expand] goes back to the call's view. */
@Composable
internal fun rememberSmallCall(calls: ShellCalls, expand: () -> Unit): SmallCall {
    val talker by calls.controller.talker.collectAsState()
    var closed by remember(calls.current?.roomId) { mutableStateOf(false) }
    val localId = calls.people.localId
    val video = calls.current?.takeIf { !closed }?.let { call ->
        val options =
            CallTileOptions(call.self, localId, calls.cameras, calls.screens != null, calls.poppedOut.keys, previewOwnScreen = false)
        smallVideo(callTiles(calls.live[call.roomId]?.participants.orEmpty(), options), calls.focused, talker, localId)
    }
    return SmallCall(
        calls = calls,
        video = video,
        closed = closed,
        reopen = { closed = false },
        shapeState = remember(video) { mutableFloatStateOf(TILE_SHAPE) },
        actions = SmallCallActions(
            expand = expand,
            close = {
                closed = true
                calls.controller.stopWatchingStreams()
            },
            mute = calls.controller::toggleMute,
            leave = calls.controller::leave,
        ),
    )
}

/**
 * The call's [video] in a small window over the rest of the app, while the call's own view does not show. It can be dragged
 * anywhere and stays where it was left ([spot]). Its buttons show while a pointer is over it; touch shows them for a
 * while at a tap, where a click goes back to the call.
 */
@Composable
fun SmallCallWindow(
    video: @Composable (Modifier) -> Unit,
    /** The video's width over its height. */
    shape: Float,
    self: SelfCallState,
    actions: SmallCallActions,
    spot: SmallCallSpot,
    onSpot: (SmallCallSpot) -> Unit,
) {
    val touch = touchInput()
    val compact = LocalWidthClass.current == WidthClass.Compact
    val corners = RoundedCornerShape(YapRadius.md)
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    var tapped by rememberFadingControls()
    val (width, height) = smallCallSize(shape, if (compact) SMALL_AREA_COMPACT else SMALL_AREA)
    BoxWithConstraints(Modifier.fillMaxSize().padding(EDGE)) {
        val freeWidth = maxWidth.value - width
        val freeHeight = maxHeight.value - height
        var dragged by remember { mutableStateOf<SmallCallSpot?>(null) }
        val now = dragged ?: spot
        val currentSpot by rememberUpdatedState(spot)
        val currentOnSpot by rememberUpdatedState(onSpot)
        Box(
            Modifier.offset((freeWidth * now.x).coerceAtLeast(0f).dp, (freeHeight * now.y).coerceAtLeast(0f).dp)
                .size(width.dp, height.dp)
                .shadow(8.dp, corners)
                .clip(corners)
                .border(1.dp, yapColors.borderNormal, corners)
                .hoverable(interaction)
                .pointerInput(freeWidth, freeHeight) {
                    detectDragGestures(
                        onDragEnd = {
                            dragged?.let(currentOnSpot)
                            dragged = null
                        },
                        onDragCancel = { dragged = null },
                    ) { change, amount ->
                        change.consume()
                        dragged = (dragged ?: currentSpot)
                            .moved(amount.x.toDp().value, amount.y.toDp().value, freeWidth, freeHeight)
                    }
                },
        ) {
            val size = if (touch) TOUCH_CONTROL else 32.dp
            ControlsOverVideo(
                shown = if (touch) tapped else hovered,
                video = {
                    video(
                        Modifier.fillMaxSize().clickable(interactionSource = null, indication = null) {
                            if (touch) tapped = !tapped else actions.expand()
                        },
                    )
                },
                top = {
                    Row(Modifier.fillMaxWidth().padding(4.dp), Arrangement.SpaceBetween) {
                        CallControl(
                            FontAwesomeIcons.Solid.Expand,
                            stringResource(Res.string.call_return),
                            actions.expand,
                            CallControlStyle.Neutral,
                            size,
                        )
                        CallControl(
                            FontAwesomeIcons.Solid.Times,
                            stringResource(Res.string.call_small_close),
                            actions.close,
                            CallControlStyle.Neutral,
                            size,
                        )
                    }
                },
                bottom = {
                    Row(Modifier.padding(4.dp), Arrangement.spacedBy(12.dp)) {
                        MuteControl(self, actions.mute, size)
                        CallControl(
                            FontAwesomeIcons.Solid.PhoneSlash,
                            stringResource(Res.string.call_leave),
                            actions.leave,
                            CallControlStyle.Danger,
                            size,
                        )
                    }
                },
            )
        }
    }
}

/** Keeps the system's small window told what it would show, for as long as this is composed. */
@Composable
fun OfferPicture(
    system: PictureInPicture,
    inCall: Boolean,
    hasVideo: Boolean,
    shape: Float,
    muted: Boolean,
    actions: SmallCallActions,
) {
    val current by rememberUpdatedState(actions)
    LaunchedEffect(system, inCall, hasVideo, shape, muted) {
        if (!hasVideo) {
            if (inCall && system.active.value) delay(VIDEO_GAP)
            system.offer(null)
            return@LaunchedEffect
        }
        system.offer(
            OfferedPicture(
                shape,
                muted,
                onMute = { current.mute() },
                onLeave = { current.leave() },
                onExpand = { current.expand() },
                onClose = { current.close() },
            ),
        )
    }
    DisposableEffect(system) { onDispose { system.offer(null) } }
}
