package org.yapyap.gui.screens.shell

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.ArrowLeft
import compose.icons.fontawesomeicons.solid.Comment
import compose.icons.fontawesomeicons.solid.CommentSlash
import compose.icons.fontawesomeicons.solid.Times
import compose.icons.fontawesomeicons.solid.WindowMaximize
import compose.icons.fontawesomeicons.solid.WindowRestore
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.LocalWidthClass
import org.yapyap.gui.components.TurnButtons
import org.yapyap.gui.components.WidthClass
import org.yapyap.gui.components.YapAvatar
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.media.ShowVideo
import org.yapyap.gui.media.Turn
import org.yapyap.gui.media.Video
import org.yapyap.gui.media.VideoView
import org.yapyap.gui.media.ZoomState
import org.yapyap.gui.media.zoomViewport
import org.yapyap.gui.media.zoomed
import org.yapyap.gui.platform.LocalFullScreen
import org.yapyap.gui.platform.touchInput
import org.yapyap.gui.state.CallTile
import org.yapyap.gui.state.CallTileContent
import org.yapyap.gui.state.CallTileOptions
import org.yapyap.gui.state.CallVideoKey
import org.yapyap.gui.state.Speaking
import org.yapyap.gui.state.StreamWindowStart
import org.yapyap.gui.state.TILE_SHAPE
import org.yapyap.gui.state.TileBox
import org.yapyap.gui.state.TileScroll
import org.yapyap.gui.state.TileSizes
import org.yapyap.gui.state.arrangeTiles
import org.yapyap.gui.state.callTiles
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.call.CallPeer
import org.yapyap.orchestrator.runtime.call.CurrentCall
import org.yapyap.orchestrator.runtime.call.SelfCallState
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.SourceKind
import org.yapyap.routing.router.PeerConnectionState
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.call_deafen
import yapyap.composeapp.generated.resources.call_join
import yapyap.composeapp.generated.resources.call_join_here
import yapyap.composeapp.generated.resources.call_layout_full
import yapyap.composeapp.generated.resources.call_layout_split
import yapyap.composeapp.generated.resources.call_media_stalled
import yapyap.composeapp.generated.resources.call_other_device
import yapyap.composeapp.generated.resources.call_people
import yapyap.composeapp.generated.resources.call_share_of
import yapyap.composeapp.generated.resources.call_share_stop_watching
import yapyap.composeapp.generated.resources.call_share_waiting
import yapyap.composeapp.generated.resources.call_speaking
import yapyap.composeapp.generated.resources.call_status_with_time
import yapyap.composeapp.generated.resources.call_undeafen
import yapyap.composeapp.generated.resources.call_voice_empty
import yapyap.composeapp.generated.resources.call_whole
import yapyap.composeapp.generated.resources.call_whole_exit
import yapyap.composeapp.generated.resources.desc_back
import yapyap.composeapp.generated.resources.room_unknown_user
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** A touch screen lower than this (a phone on its side) shows a large video alone, its controls fading. */
private val LOW_SCREEN = 480.dp
internal val CONTROLS_SHOWN = 3.seconds

/** How far one step of the mouse wheel moves a row of tiles. */
private val WHEEL_STEP = 48.dp

/** The most pictures the slim bar shows of who is in a call. */
private const val BAR_PICTURES = 5

/** How the call view gets video. */
class CallVideos(
    val show: ShowVideo,
    /** [org.yapyap.gui.state.OpenedCamera.mirrored] for our own camera. */
    val selfMirrored: Boolean,
    /** Changes between a phone's front and back camera; null where there is no other to change to. */
    val onSwitchCamera: (() -> Unit)?,
    /** How this user turned each video; one that is not here is as it arrived. */
    val turns: Map<CallVideoKey, Turn>,
    val onTurn: (key: CallVideoKey, clockwise: Boolean) -> Unit,
) {
    fun turnOf(key: CallVideoKey?): Turn = turns[key] ?: Turn.None
}

/** What a click on a video and its buttons do. */
class CallVideoActions(
    /** Makes a video large, or small again. */
    val onFocus: (CallVideoKey) -> Unit,
    /** Null where the platform has no windows. */
    val onPopOut: ((CallVideoKey, StreamWindowStart) -> Unit)?,
    val onBringBack: (CallVideoKey) -> Unit,
)

/** The header's ways out of a call view; null leaves one out. */
class CallViewLayout(
    /** The arrow at the start: to the chat where only one of the two fits, or to a room list the call covers. */
    val onBack: (() -> Unit)?,
    /** Changes between the call beside the chat and the call alone. */
    val onToggleSplit: (() -> Unit)?,
    val split: Boolean,
    /** Changes between the call in its pane and over the whole window. */
    val onToggleWhole: (() -> Unit)?,
    val whole: Boolean,
    /** Gives the large video the phone's whole screen, or ends that; null where there is no such thing. */
    val onToggleFullscreen: (() -> Unit)?,
    val fullscreen: Boolean,
)

/**
 * [roomId]'s call (docs/modules/gui/12-call-screen.md): its people and videos as tiles, one of them large when focused, over
 * this device's buttons and a tray with the volumes. The same view serves a pane, the whole window and a phone. Outside the
 * call it shows who is there, with a button to join.
 */
@Composable
internal fun CallView(
    calls: ShellCalls,
    roomId: RoomId,
    title: String,
    videoActions: CallVideoActions,
    actions: CallActions,
    layout: CallViewLayout,
    modifier: Modifier = Modifier,
) {
    val self = calls.self(roomId)
    val people = calls.people
    // A new share starts without its preview.
    var previewing by remember(self?.published?.get(SourceKind.SCREEN)) { mutableStateOf(false) }
    val tiles = callTiles(
        calls.participants(roomId),
        CallTileOptions(self, people.localId, calls.cameras, calls.screens != null, calls.poppedOut.keys, previewing),
    )
    val stage = tiles.firstOrNull { it.video && it.videoKey != null && it.videoKey == calls.focused }
    BoxWithConstraints(modifier.background(yapColors.bgApp)) {
        val height = maxHeight
        if (stage != null && videoAlone(layout.fullscreen, height)) {
            VideoAlone(calls, roomId, title, stage, layout, videoActions.onFocus) {
                CallButtons(calls, roomId, actions, Modifier.padding(top = 12.dp, bottom = 12.dp))
            }
        } else {
            Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                CallHeader(calls, roomId, title, layout)
                calls.poppedOut.keys.forEach { key ->
                    key(key) {
                        PoppedOutStrip(
                            streamActions(key.account, people, calls.screens),
                            onBringBack = { videoActions.onBringBack(key) },
                            Modifier.padding(horizontal = 12.dp).padding(bottom = 12.dp),
                        )
                    }
                }
                val connections = if (self != null) accountConnections(calls.current?.peers.orEmpty()) else emptyMap()
                val speaking = if (self != null) calls.speaking else Speaking.NONE
                TileArea(tiles, stage, speaking, people, Modifier.weight(1f).fillMaxWidth()) { tile, tileModifier, onShape ->
                    val account = tile.participant.account
                    val own = account == people.localId
                    RoomCallTile(
                        calls = calls,
                        tile = tile,
                        self = self,
                        stage = tile === stage,
                        // Who has two tiles speaks from the first.
                        speaking = tiles.first { it.participant.account == account } === tile &&
                                (own && speaking.self || account in speaking.accounts),
                        connection = connections[account].takeUnless { own },
                        videoActions = videoActions,
                        onPreview = { previewing = !previewing },
                        onToggleFullscreen = layout.onToggleFullscreen,
                        modifier = tileModifier,
                        onShape = onShape,
                    )
                }
                if (self != null) CallViewTray(calls, roomId, self, stage, actions.deafen, height) else Spacer(Modifier.height(12.dp))
                CallButtons(calls, roomId, actions, Modifier.padding(bottom = 16.dp, top = 4.dp))
                if (self == null) Spacer(Modifier.height(16.dp))
            }
        }
    }
}

/** One of the tiles of a call [self] is our part in, null outside it; the [stage] is the large one. */
@Composable
private fun RoomCallTile(
    calls: ShellCalls,
    tile: CallTile,
    self: SelfCallState?,
    stage: Boolean,
    speaking: Boolean,
    connection: PeerConnectionState?,
    videoActions: CallVideoActions,
    onPreview: () -> Unit,
    onToggleFullscreen: (() -> Unit)?,
    modifier: Modifier,
    onShape: (Float) -> Unit,
) {
    val people = calls.people
    val videos = calls.videos
    val screens = calls.screens
    val account = tile.participant.account
    val key = tile.videoKey
    val watched = stage && tile.content == CallTileContent.Screen
    val ownWindow = key?.takeIf { watched }?.let { screen ->
        videoActions.onPopOut?.let { popOut -> { start: StreamWindowStart -> popOut(screen, start) } }
    }
    CallTileView(
        tile = tile,
        people = people,
        video = calls.videoOf(tile),
        show = videos.show,
        mirrored = calls.mirrored(tile),
        speaking = speaking,
        connection = connection,
        actions = CallTileActions(
            onClick = key?.takeIf { tile.video }?.let { { videoActions.onFocus(it) } },
            onWatch = screens?.takeIf { tile.unwatched && self != null }?.let { { it.watch(account) } },
            onStopWatching = screens?.takeIf { tile.content == CallTileContent.Screen }
                ?.let { { it.stopWatching(account) } },
            onSwitchCamera = videos.onSwitchCamera
                .takeIf { account == people.localId && tile.content == CallTileContent.Camera },
            onPreview = onPreview,
            onStopSharing = screens?.stop,
            onTurn = key?.takeIf { stage }?.let { { clockwise -> videos.onTurn(it, clockwise) } },
            onPopOut = ownWindow?.let { { it(StreamWindowStart.Window) } },
            onFullscreen = onToggleFullscreen.takeIf { stage } ?: ownWindow?.let { { it(StreamWindowStart.Fullscreen) } },
        ),
        modifier = modifier,
        stage = stage,
        turn = videos.turnOf(key),
        stream = if (watched) streamActions(account, people, screens) else null,
        onShape = onShape,
    )
}

/** The large video with nothing beside it, for touch: a tap shows the header and [buttons] over it for a while. */
@Composable
private fun VideoAlone(
    calls: ShellCalls,
    roomId: RoomId,
    title: String,
    stage: CallTile,
    layout: CallViewLayout,
    onFocus: (CallVideoKey) -> Unit,
    buttons: @Composable () -> Unit,
) {
    val videos = calls.videos
    val key = stage.videoKey
    val over = CallViewLayout(
        onBack = if (layout.fullscreen) layout.onToggleFullscreen else key?.let { { onFocus(it) } },
        onToggleSplit = null,
        split = false,
        onToggleWhole = null,
        whole = false,
        onToggleFullscreen = null,
        fullscreen = false,
    )
    var controlsShown by rememberFadingControls()
    ControlsOverVideo(
        shown = controlsShown,
        video = {
            var landscape by remember(key) { mutableStateOf(false) }
            WholeScreen(landscape = layout.fullscreen && landscape)
            ZoomableVideo(
                calls.videoOf(stage),
                videos.show,
                calls.mirrored(stage),
                Modifier.toWindowEdges(),
                turn = videos.turnOf(key),
                onTap = { controlsShown = !controlsShown },
                onShape = { landscape = it > 1f },
            )
        },
        top = {
            CallHeader(
                calls,
                roomId,
                title,
                over,
                onTurn = key?.let { { clockwise -> videos.onTurn(it, clockwise) } },
                onStopWatching = calls.screens?.takeIf { stage.content == CallTileContent.Screen }
                    ?.let { { it.stopWatching(stage.participant.account) } },
            )
        },
        bottom = buttons,
    )
}

/** This device's buttons in [roomId]'s call, or the one to join it. */
@Composable
private fun CallButtons(calls: ShellCalls, roomId: RoomId, actions: CallActions, modifier: Modifier) {
    val self = calls.self(roomId)
    if (self != null) {
        CallControls(self, actions, calls.screens, calls.outputControl, modifier)
    } else if (!LocalReadOnly.current) {
        val label = if (calls.onOtherDevice(roomId)) Res.string.call_join_here else Res.string.call_join
        JoinPill(stringResource(label), actions.join)
    }
}

/** The volumes of [roomId]'s call, which [self] is in, over [available] height; closed until it is opened. */
@Composable
private fun CallViewTray(
    calls: ShellCalls,
    roomId: RoomId,
    self: SelfCallState,
    stage: CallTile?,
    onDeafen: () -> Unit,
    available: Dp,
) {
    var open by rememberSaveable { mutableStateOf(false) }
    val people = calls.people
    CallTray(
        open = open,
        onOpen = { open = it },
        // A pointer has them on the video ([StreamBar]).
        stream = stage?.takeIf { touchInput() && it.content == CallTileContent.Screen }?.participant?.account
            ?.let { streamActions(it, people, calls.screens) },
        others = calls.participants(roomId).map { it.account }.filter { it != people.localId },
        people = people,
        deafen = calls.outputControl?.let { { DeafenRow(self, onDeafen) } },
        available = available,
    )
}

/** The settings of [account]'s screen, for the tray and for a window of its own. */
@Composable
internal fun streamActions(account: AccountId, people: CallPeople, screens: CallScreens?): StreamActions = StreamActions(
    title = stringResource(
        Res.string.call_share_of,
        people.names[account] ?: stringResource(Res.string.room_unknown_user),
    ),
    volume = people.streamVolumes[account] ?: 1.0,
    maxVolume = people.maxVolume,
    onVolume = { people.onStreamVolume(account, it) },
    onStopWatching = screens?.let { { it.stopWatching(account) } },
)

@Composable
private fun DeafenRow(self: SelfCallState, onDeafen: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        DeafenControl(self, onDeafen, TOUCH_CONTROL)
        BasicText(
            stringResource(if (self.deafened) Res.string.call_undeafen else Res.string.call_deafen),
            style = yapType.bodyMdMedium.copy(color = yapColors.textDefault),
        )
    }
}

/** The tiles where [arrangeTiles] puts them; those it has no room for scroll, and a speaker out of view is named. */
@Composable
private fun TileArea(
    tiles: List<CallTile>,
    stage: CallTile?,
    speaking: Speaking,
    people: CallPeople,
    modifier: Modifier,
    drawTile: @Composable (CallTile, Modifier, (Float) -> Unit) -> Unit,
) {
    if (tiles.isEmpty()) {
        Box(modifier, contentAlignment = Alignment.Center) {
            BasicText(
                stringResource(Res.string.call_voice_empty),
                style = yapType.bodyMd.copy(color = yapColors.textMuted),
            )
        }
        return
    }
    val sizes = if (LocalWidthClass.current == WidthClass.Compact) TileSizes.COMPACT else TileSizes.DESKTOP
    val others = tiles.filter { it !== stage }
    var shape by remember(stage?.videoKey) { mutableFloatStateOf(TILE_SHAPE) }
    BoxWithConstraints(modifier.padding(horizontal = sizes.gap.dp)) {
        val arrangement = arrangeTiles(
            others.map { it.video },
            maxWidth.value,
            maxHeight.value,
            shape.takeIf { stage != null },
            sizes,
        )
        val stageBox = arrangement.stage
        if (stage != null && stageBox != null) {
            key(stage.videoKey) { drawTile(stage, Modifier.at(stageBox)) { shape = it } }
        }
        // A list of its own per direction, so that turning the window does not keep a scroll meant for the other.
        val scroll = key(arrangement.scroll) { rememberScrollState() }
        Box(Modifier.at(arrangement.list).scrollable(arrangement.scroll, scroll)) {
            Box(Modifier.size(arrangement.contentWidth.dp, arrangement.contentHeight.dp)) {
                others.forEachIndexed { index, tile ->
                    key(tile.participant.account, tile.content is CallTileContent.OwnScreen, tile.videoKey) {
                        drawTile(tile, Modifier.at(arrangement.tiles[index])) {}
                    }
                }
            }
        }
        val density = LocalDensity.current
        val (before, after) = arrangement.outOfView(with(density) { scroll.value.toDp().value })
        fun speaker(indices: List<Int>): String? = indices.map { others[it].participant.account }
            .firstOrNull { it in speaking.accounts }
            ?.let { people.names[it] }
        val vertical = arrangement.scroll == TileScroll.VERTICAL
        Box(Modifier.at(arrangement.list)) {
            speaker(before)?.let {
                SpeakerNote(it, Modifier.align(if (vertical) Alignment.TopCenter else Alignment.CenterStart))
            }
            speaker(after)?.let {
                SpeakerNote(it, Modifier.align(if (vertical) Alignment.BottomCenter else Alignment.CenterEnd))
            }
        }
    }
}

private fun Modifier.at(box: TileBox): Modifier = offset(box.x.dp, box.y.dp).size(box.width.dp, box.height.dp)

/** Scrolls [direction]'s way; the mouse wheel moves a sideways list too. */
private fun Modifier.scrollable(direction: TileScroll, state: ScrollState): Modifier = when (direction) {
    TileScroll.NONE -> this
    TileScroll.VERTICAL -> verticalScroll(state)
    TileScroll.HORIZONTAL -> pointerInput(state) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent()
                if (event.type != PointerEventType.Scroll) continue
                val moved = event.changes.sumOf { it.scrollDelta.y.toDouble() }.toFloat()
                if (moved != 0f) state.dispatchRawDelta(moved * WHEEL_STEP.toPx())
            }
        }
    }.horizontalScroll(state)
}

/** Says at the edge of a scrolled list who speaks beyond it. */
@Composable
private fun SpeakerNote(name: String, modifier: Modifier) {
    Pill(stringResource(Res.string.call_speaking, name), yapColors.statusOnline, modifier.padding(4.dp))
}

@Composable
private fun CallHeader(
    calls: ShellCalls,
    roomId: RoomId,
    title: String,
    layout: CallViewLayout,
    /** Turns the video this is over; null where it is over none. */
    onTurn: ((clockwise: Boolean) -> Unit)? = null,
    /** Closes the watched screen this is over; null where it is over none. */
    onStopWatching: (() -> Unit)? = null,
) {
    Row(
        Modifier.fillMaxWidth().padding(start = 12.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        layout.onBack?.let {
            YapIconButton(FontAwesomeIcons.Solid.ArrowLeft, stringResource(Res.string.desc_back), it, size = 20.dp)
        }
        Column(Modifier.weight(1f).padding(start = 4.dp)) {
            BasicText(
                title,
                style = yapType.bodyMdMedium.copy(color = yapColors.textStrong),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            // The tiles' place says that nobody is here.
            if (calls.participants(roomId).isNotEmpty() || calls.stalled) CallStatus(calls, roomId)
        }
        onTurn?.let { turn -> TurnButtons(turn) }
        layout.onToggleSplit?.let {
            YapIconButton(
                if (layout.split) FontAwesomeIcons.Solid.CommentSlash else FontAwesomeIcons.Solid.Comment,
                stringResource(if (layout.split) Res.string.call_layout_full else Res.string.call_layout_split),
                it,
            )
        }
        layout.onToggleWhole?.let {
            YapIconButton(
                if (layout.whole) FontAwesomeIcons.Solid.WindowRestore else FontAwesomeIcons.Solid.WindowMaximize,
                stringResource(if (layout.whole) Res.string.call_whole_exit else Res.string.call_whole),
                it,
            )
        }
        onStopWatching?.let {
            YapIconButton(FontAwesomeIcons.Solid.Times, stringResource(Res.string.call_share_stop_watching), it)
        }
    }
}

/** How the call stands, or how many people are in it, with its running time. */
@Composable
private fun CallStatus(calls: ShellCalls, roomId: RoomId) {
    val participants = calls.participants(roomId)
    val ringOut = calls.ringOut(roomId)
    val label = when {
        calls.stalled -> stringResource(Res.string.call_media_stalled)
        participants.isEmpty() -> stringResource(Res.string.call_voice_empty)
        ringOut != null -> stringResource(ringOutLabel(ringOut))
        calls.onOtherDevice(roomId) -> stringResource(Res.string.call_other_device)
        else -> pluralStringResource(Res.plurals.call_people, participants.size, participants.size)
    }
    val since = calls.live[roomId]?.since?.takeIf { participants.isNotEmpty() && !calls.stalled }
    BasicText(
        if (since == null) label else stringResource(Res.string.call_status_with_time, label, elapsed(since)),
        style = yapType.bodyXs.copy(color = if (calls.stalled) yapColors.danger else yapColors.textSubtle),
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
    )
}

/** A video whole on black with nothing over it, or that it is waited for. */
@Composable
internal fun BareVideo(
    video: Video?,
    show: ShowVideo,
    mirrored: Boolean,
    modifier: Modifier,
    turn: Turn = Turn.None,
    onShape: (Float) -> Unit = {},
) {
    Box(modifier.background(Color.Black), contentAlignment = Alignment.Center) {
        if (video != null) {
            VideoView(video, show, mirrored, Modifier.fillMaxSize(), cropped = false, turn = turn, onShape = onShape)
        } else {
            BasicText(
                stringResource(Res.string.call_share_waiting),
                style = yapType.bodySm.copy(color = yapColors.textMuted),
            )
        }
    }
}

/**
 * [BareVideo] that zooms: a pinch, the scroll wheel, and a double tap or click unless [onDoubleTap] takes it. Zoomed in, it
 * is dragged around.
 */
@Composable
internal fun ZoomableVideo(
    video: Video?,
    show: ShowVideo,
    mirrored: Boolean,
    modifier: Modifier,
    turn: Turn = Turn.None,
    onTap: () -> Unit = {},
    onDoubleTap: (() -> Unit)? = null,
    onShape: (Float) -> Unit = {},
) {
    val zoom = remember(video, turn) { ZoomState() }
    // NaN until the first frame; the zoom then keeps to the picture's edges, not to the black around it.
    var shape by remember(video) { mutableFloatStateOf(Float.NaN) }
    val currentOnTap by rememberUpdatedState(onTap)
    val currentOnDoubleTap by rememberUpdatedState(onDoubleTap)
    Box(
        modifier.background(Color.Black).clipToBounds().zoomViewport(
            zoom,
            onTap = { currentOnTap() },
            onDoubleTap = { point ->
                val taken = currentOnDoubleTap
                if (taken != null) taken() else zoom.toggle(point)
            },
        ),
        contentAlignment = Alignment.Center,
    ) {
        BareVideo(
            video,
            show,
            mirrored,
            (if (shape.isNaN()) Modifier.fillMaxSize() else Modifier.aspectRatio(shape)).zoomed(zoom),
            turn = turn,
            onShape = {
                shape = it
                onShape(it)
            },
        )
    }
}

/** While this is in composition the video has the phone's screen to itself ([LocalFullScreen]). */
@Composable
private fun WholeScreen(landscape: Boolean) {
    val screen = LocalFullScreen.current ?: return
    LaunchedEffect(screen, landscape) { screen.enter(landscape) }
    DisposableEffect(screen) { onDispose(screen::exit) }
}

/** Fills the window under a display cutout and the system's bars too, which the app's root keeps clear of. */
@Composable
private fun Modifier.toWindowEdges(): Modifier {
    val insets = WindowInsets.safeDrawing
    return layout { measurable, constraints ->
        val left = insets.getLeft(this, layoutDirection)
        val top = insets.getTop(this)
        val width = constraints.maxWidth + left + insets.getRight(this, layoutDirection)
        val height = constraints.maxHeight + top + insets.getBottom(this)
        val video = measurable.measure(Constraints.fixed(width, height))
        layout(constraints.maxWidth, constraints.maxHeight) { video.place(-left, -top) }
    }
}

/** Whether a large video shows with nothing beside it: asked for, or on a phone's side, where there is no room for more. */
@Composable
internal fun videoAlone(fullscreen: Boolean, height: Dp): Boolean = touchInput() && (fullscreen || height < LOW_SCREEN)

/** Whether the controls over a video show, for touch: at first and from each time it is set, for a while. */
@Composable
internal fun rememberFadingControls(): MutableState<Boolean> {
    val shown = remember { mutableStateOf(true) }
    LaunchedEffect(shown.value) {
        if (shown.value) {
            delay(CONTROLS_SHOWN)
            shown.value = false
        }
    }
    return shown
}

/** [video] with [top] and [bottom] over it while [shown]. */
@Composable
internal fun ControlsOverVideo(
    shown: Boolean,
    video: @Composable () -> Unit,
    top: @Composable () -> Unit,
    bottom: @Composable () -> Unit,
) {
    Box(Modifier.fillMaxSize()) {
        video()
        AnimatedVisibility(shown, Modifier.align(Alignment.TopCenter), enter = fadeIn(), exit = fadeOut()) {
            Box(Modifier.fillMaxWidth().background(yapColors.scrim)) { top() }
        }
        AnimatedVisibility(shown, Modifier.align(Alignment.BottomCenter), enter = fadeIn(), exit = fadeOut()) {
            Box(
                Modifier.fillMaxWidth().background(yapColors.scrim),
                contentAlignment = Alignment.Center,
            ) { bottom() }
        }
    }
}

/**
 * [roomId]'s call above its chat while its view does not show: who is in it and for how long, with [action] to join it or
 * return to its view.
 */
@Composable
internal fun CallRoomBar(calls: ShellCalls, roomId: RoomId, actionLabel: String, action: (() -> Unit)?) {
    val colors = yapColors
    val names = calls.people.names
    Row(
        Modifier.fillMaxWidth().background(colors.bgRaised).padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy((-8).dp)) {
            calls.participants(roomId).take(BAR_PICTURES).forEach {
                YapAvatar(it.account, names[it.account] ?: stringResource(Res.string.room_unknown_user), size = 28.dp)
            }
        }
        Box(Modifier.weight(1f)) { CallStatus(calls, roomId) }
        action?.let { JoinPill(actionLabel, it) }
    }
}

/**
 * The video for [key] in [current]: our own camera (what we send), or a camera or screen another account sends to
 * this device. Null while there is none, and for a screen of our own.
 */
internal fun videoFor(key: CallVideoKey, current: CurrentCall?, localId: AccountId?): Video? {
    if (current == null) return null
    if (key.account == localId) {
        return if (key.kind == SourceKind.CAMERA) current.self.published[SourceKind.CAMERA]?.let(Video::Local) else null
    }
    return current.peers.filter { it.account == key.account }
        .firstNotNullOfOrNull { it.streams[key.kind] }?.let(Video::Remote)
}

/** Per account, its best direct connection over its devices in the call. */
private fun accountConnections(peers: List<CallPeer>): Map<AccountId, PeerConnectionState> =
    peers.groupBy { it.account }.mapValues { (_, devices) ->
        val states = devices.map { it.connection }
        when {
            PeerConnectionState.CONNECTED in states -> PeerConnectionState.CONNECTED
            PeerConnectionState.CONNECTING in states -> PeerConnectionState.CONNECTING
            else -> PeerConnectionState.FAILED
        }
    }

/** Time since [since] as m:ss or h:mm:ss, ticking every second. */
@Composable
private fun elapsed(since: Instant): String {
    val now by produceState(Clock.System.now(), since) {
        while (true) {
            value = Clock.System.now()
            delay(1.seconds)
        }
    }
    return formatElapsed(now - since)
}

private fun formatElapsed(duration: Duration): String {
    val total = duration.inWholeSeconds.coerceAtLeast(0)
    val hours = total / 3600
    val minutes = (total % 3600) / 60
    val seconds = (total % 60).toString().padStart(2, '0')
    return if (hours > 0) "$hours:${minutes.toString().padStart(2, '0')}:$seconds" else "$minutes:$seconds"
}

