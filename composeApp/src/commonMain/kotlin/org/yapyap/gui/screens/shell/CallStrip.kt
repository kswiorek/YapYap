package org.yapyap.gui.screens.shell

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Compress
import compose.icons.fontawesomeicons.solid.Desktop
import compose.icons.fontawesomeicons.solid.ExclamationTriangle
import compose.icons.fontawesomeicons.solid.Expand
import compose.icons.fontawesomeicons.solid.ExternalLinkAlt
import compose.icons.fontawesomeicons.solid.Eye
import compose.icons.fontawesomeicons.solid.EyeSlash
import compose.icons.fontawesomeicons.solid.Headphones
import compose.icons.fontawesomeicons.solid.Microphone
import compose.icons.fontawesomeicons.solid.MicrophoneSlash
import compose.icons.fontawesomeicons.solid.Phone
import compose.icons.fontawesomeicons.solid.PhoneSlash
import compose.icons.fontawesomeicons.solid.Signal
import compose.icons.fontawesomeicons.solid.Stop
import compose.icons.fontawesomeicons.solid.SyncAlt
import compose.icons.fontawesomeicons.solid.Video
import compose.icons.fontawesomeicons.solid.VideoSlash
import compose.icons.fontawesomeicons.solid.VolumeMute
import compose.icons.fontawesomeicons.solid.VolumeUp
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.ContextMenuItem
import org.yapyap.gui.components.LocalWidthClass
import org.yapyap.gui.components.WidthClass
import org.yapyap.gui.components.YapAvatar
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.components.YapTooltip
import org.yapyap.gui.components.YapActionMenuArea
import org.yapyap.gui.media.ShowVideo
import org.yapyap.gui.media.Video
import org.yapyap.gui.media.VideoView
import org.yapyap.gui.prefs.StreamQuality
import org.yapyap.gui.state.CallVideoKey
import org.yapyap.gui.state.Speaking
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.media.AudioApp
import org.yapyap.media.AudioAppId
import org.yapyap.media.MediaDevice
import org.yapyap.media.MediaDeviceId
import org.yapyap.orchestrator.runtime.call.CallParticipant
import org.yapyap.orchestrator.runtime.call.CallPeer
import org.yapyap.orchestrator.runtime.call.CurrentCall
import org.yapyap.orchestrator.runtime.call.RoomCall
import org.yapyap.orchestrator.runtime.call.SelfCallState
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.SourceKind
import org.yapyap.routing.router.PeerConnectionState
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.call_calling
import yapyap.composeapp.generated.resources.call_camera_off
import yapyap.composeapp.generated.resources.call_camera_on
import yapyap.composeapp.generated.resources.call_camera_switch
import yapyap.composeapp.generated.resources.call_deafen
import yapyap.composeapp.generated.resources.call_in_progress
import yapyap.composeapp.generated.resources.call_join
import yapyap.composeapp.generated.resources.call_join_here
import yapyap.composeapp.generated.resources.call_leave
import yapyap.composeapp.generated.resources.call_media_stalled
import yapyap.composeapp.generated.resources.call_mute
import yapyap.composeapp.generated.resources.call_mute_for_me
import yapyap.composeapp.generated.resources.call_muted_for_me
import yapyap.composeapp.generated.resources.call_other_device
import yapyap.composeapp.generated.resources.call_peer_connecting
import yapyap.composeapp.generated.resources.call_peer_failed
import yapyap.composeapp.generated.resources.call_share_hide_preview
import yapyap.composeapp.generated.resources.call_share_live
import yapyap.composeapp.generated.resources.call_share_live_badge
import yapyap.composeapp.generated.resources.call_share_of
import yapyap.composeapp.generated.resources.call_share_popped_out
import yapyap.composeapp.generated.resources.call_share_preview
import yapyap.composeapp.generated.resources.call_share_start
import yapyap.composeapp.generated.resources.call_share_stop
import yapyap.composeapp.generated.resources.call_share_stop_watching
import yapyap.composeapp.generated.resources.call_share_waiting
import yapyap.composeapp.generated.resources.call_share_watch
import yapyap.composeapp.generated.resources.call_share_yours
import yapyap.composeapp.generated.resources.call_share_yours_watched
import yapyap.composeapp.generated.resources.call_status_with_time
import yapyap.composeapp.generated.resources.call_stream_volume
import yapyap.composeapp.generated.resources.call_undeafen
import yapyap.composeapp.generated.resources.call_unmute
import yapyap.composeapp.generated.resources.call_unmute_for_me
import yapyap.composeapp.generated.resources.call_user_volume
import yapyap.composeapp.generated.resources.call_video_bring_back
import yapyap.composeapp.generated.resources.call_video_full_view
import yapyap.composeapp.generated.resources.call_video_pop_out
import yapyap.composeapp.generated.resources.call_voice_empty
import yapyap.composeapp.generated.resources.call_volume_percent
import yapyap.composeapp.generated.resources.room_unknown_user
import kotlin.math.roundToInt
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private val PARTICIPANT_AVATAR = 64.dp

/** A call control's size on a Compact window: a full touch target. */
internal val TOUCH_CONTROL = 48.dp
private val BADGE = 22.dp
private val VIDEO_TILE_WIDTH = 320.dp

/** How a round call control looks: [Toggled] is a muted mic or deafened headphones. */
enum class CallControlStyle { Neutral, Active, Toggled, Danger, Positive }

/**
 * A room's call under its chat header, like Discord's DM call panel: who is in it, with their mute and deafen
 * badges, and this device's controls. Shown while the room has a live call, and always in a voice channel, where
 * it is the channel's view of who sits there. While this device is in the call, tiles show speaking rings and
 * how the direct connection to each peer stands, and right-clicking (on touch, long-pressing) another participant
 * offers a mute and a volume for this user only. Once anyone has a camera on, everyone shows as a video tile, and the
 * cameras on screen are watched; where [cameras] is off (no `video` capability), cameras are neither shown nor
 * watched. Its controls take a full touch target on a Compact window.
 */
@Composable
fun CallStrip(
    roomId: RoomId,
    call: RoomCall?,
    current: CurrentCall?,
    localId: AccountId?,
    names: Map<AccountId, String>,
    speaking: Speaking,
    mutedForMe: Set<AccountId>,
    onToggleUserMuted: (AccountId) -> Unit,
    /** This user's volume for each account's voice and screen share sound; missing is 1. */
    volumes: Map<AccountId, Double>,
    streamVolumes: Map<AccountId, Double>,
    onUserVolume: (AccountId, Double) -> Unit,
    onStreamVolume: (AccountId, Double) -> Unit,
    videos: CallVideos,
    /** False hides and never watches cameras (no `video` capability). */
    cameras: Boolean,
    /** Null hides screen sharing (no `screenShare` capability). */
    screens: CallScreens?,
    /** The focused video; it shows as the stage above the rest when it is on screen here. */
    focused: CallVideoKey?,
    /** Screens shown in their own OS window, so not drawn here. */
    poppedOut: Set<CallVideoKey>,
    /** A click on a video: toggles its focus. */
    onFocus: (CallVideoKey) -> Unit,
    onFullView: (CallVideoKey) -> Unit,
    /** Null where a screen cannot be popped out. */
    onPopOut: ((CallVideoKey) -> Unit)?,
    onBringBack: (CallVideoKey) -> Unit,
    onJoin: () -> Unit,
    onLeave: () -> Unit,
    onMute: () -> Unit,
    onDeafen: () -> Unit,
    /** Null hides the camera button (no `video` capability). */
    onCamera: (() -> Unit)?,
    /** Null hides the phone's output control ([AudioOutputControl]); the desktop picks its speaker in settings. */
    outputControl: (@Composable (Dp) -> Unit)?,
    /** The audio or video system stopped responding; the status says to restart. */
    mediaStalled: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val colors = yapColors
    val participants = call?.participants.orEmpty()
    val inThisCall = current?.roomId == roomId
    val camerasShown = cameras && inThisCall
    val controlSize = if (LocalWidthClass.current == WidthClass.Compact) TOUCH_CONTROL else 44.dp
    val activeSpeaking = if (inThisCall) speaking else Speaking.NONE
    val connections = if (inThisCall) accountConnections(current.peers) else emptyMap()
    val elsewhere = !inThisCall && participants.any { it.account == localId }
    // Cameras are watched while this view shows them (design §12.4.4), and no longer once it goes away.
    val watchedCameras = if (camerasShown) {
        participants.filter { it.camera && it.account != localId }.map { it.account }.toSet()
    } else {
        emptySet()
    }
    LaunchedEffect(watchedCameras) { videos.onShow(watchedCameras) }
    DisposableEffect(Unit) { onDispose { videos.onShow(emptySet()) } }
    val unknown = stringResource(Res.string.room_unknown_user)
    // The screens this device watches (none while screens are hidden), and the cameras in the call: what can hold focus.
    val watched: Set<AccountId> = if (inThisCall && screens != null) {
        current.self.watching.filterValues { SourceKind.SCREEN in it }.keys
    } else {
        emptySet()
    }
    val screenKeys = participants.filter { it.streaming && it.account != localId && it.account in watched }
        .map { CallVideoKey(it.account, SourceKind.SCREEN) }
        .filter { it !in poppedOut }
    val cameraKeys = if (camerasShown) {
        participants.filter { it.camera }.map { CallVideoKey(it.account, SourceKind.CAMERA) }
    } else {
        emptyList()
    }
    val focus = VideoFocus(
        stage = focused?.takeIf { it in screenKeys || it in cameraKeys },
        poppedOut = poppedOut,
        onFocus = onFocus,
        onFullView = onFullView,
        onPopOut = onPopOut,
        onBringBack = onBringBack,
    )
    val shownVideos = participants.associate { participant ->
        participant.account to if (camerasShown && participant.camera) {
            videoFor(CallVideoKey(participant.account, SourceKind.CAMERA), current, localId)
        } else {
            null
        }
    }
    val anyVideo = camerasShown && participants.any { it.camera }
    var picking by remember { mutableStateOf(false) }
    val status = when {
        mediaStalled -> Res.string.call_media_stalled
        inThisCall && participants.all { it.account == localId } -> Res.string.call_calling
        elsewhere -> Res.string.call_other_device
        participants.isEmpty() -> Res.string.call_voice_empty
        else -> Res.string.call_in_progress
    }
    Column(
        modifier.fillMaxWidth().background(colors.bgApp).padding(horizontal = 16.dp, vertical = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        focus.stage?.let { key ->
            val stopWatching: () -> Unit = { screens?.stopWatching(key.account) }
            FocusPanel(
                key = key,
                title = if (key.kind == SourceKind.SCREEN) {
                    stringResource(Res.string.call_share_of, names[key.account] ?: unknown)
                } else {
                    names[key.account] ?: unknown
                },
                video = videoFor(key, current, localId),
                mirrored = key.account == localId && videos.selfMirrored,
                show = videos.show,
                focus = focus,
                stop = if (key.kind == SourceKind.SCREEN && screens != null) {
                    stopWatching
                } else {
                    null
                },
            )
        }
        if (inThisCall && screens != null) {
            Streams(participants, current, localId, names, videos, screens, watched, focus)
        }
        if (participants.isNotEmpty()) {
            BoxWithConstraints {
                // Two people's videos side by side on a phone.
                val compact = LocalWidthClass.current == WidthClass.Compact
                val gap = if (compact) 12.dp else 20.dp
                val tileWidth = if (compact) minOf(VIDEO_TILE_WIDTH, (maxWidth - gap) / 2) else VIDEO_TILE_WIDTH
                Row(
                    Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(gap),
                ) {
                    // Watched screens other than the stage: small tiles at the start of the row.
                    if (focus.stage != null) {
                        screenKeys.filter { it != focus.stage }.forEach { key ->
                            ScreenTile(
                                name = names[key.account] ?: unknown,
                                tileWidth = tileWidth,
                                video = videoFor(key, current, localId),
                                show = videos.show,
                                onClick = { focus.onFocus(key) },
                            )
                        }
                    }
                    participants.forEach { participant ->
                        val isSelf = participant.account == localId
                        if (anyVideo) {
                            // A focused camera is the stage; its tile is not repeated here.
                            if (focus.stage == CallVideoKey(participant.account, SourceKind.CAMERA)) return@forEach
                            VideoTile(
                                participant = participant,
                                names = names,
                                tileWidth = tileWidth,
                                video = shownVideos[participant.account],
                                show = videos.show,
                                mirrored = isSelf && videos.selfMirrored,
                                speaking = (isSelf && activeSpeaking.self) || participant.account in activeSpeaking.accounts,
                                onFocus = { focus.onFocus(CallVideoKey(participant.account, SourceKind.CAMERA)) },
                                onSwitchCamera = videos.onSwitchCamera.takeIf { isSelf && participant.camera },
                            )
                            return@forEach
                        }
                        ParticipantTile(
                            participant = participant,
                            names = names,
                            // Our tile also covers our other devices in the call.
                            speaking = (isSelf && activeSpeaking.self) || participant.account in activeSpeaking.accounts,
                            connection = connections[participant.account].takeUnless { isSelf },
                            mutedForMe = participant.account in mutedForMe,
                            menuEnabled = !isSelf,
                            onToggleUserMuted = { onToggleUserMuted(participant.account) },
                            volume = volumes[participant.account] ?: 1.0,
                            streamVolume = streamVolumes[participant.account] ?: 1.0,
                            onUserVolume = { onUserVolume(participant.account, it) },
                            onStreamVolume = { onStreamVolume(participant.account, it) },
                        )
                    }
                }
            }
        }
        CallStatus(status, call?.since?.takeIf { participants.isNotEmpty() && !elsewhere && !mediaStalled }, mediaStalled)
        Row(
            Modifier.padding(top = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (inThisCall) {
                MuteControl(current.self, onMute, size = controlSize)
                DeafenControl(current.self, onDeafen, size = controlSize)
                onCamera?.let { CameraControl(current.self, it, size = controlSize) }
                outputControl?.invoke(controlSize)
                screens?.let {
                    val sharing = SourceKind.SCREEN in current.self.published
                    CallControl(
                        FontAwesomeIcons.Solid.Desktop,
                        stringResource(if (sharing) Res.string.call_share_stop else Res.string.call_share_start),
                        { if (sharing) it.stop() else picking = true },
                        if (sharing) CallControlStyle.Active else CallControlStyle.Neutral,
                        size = controlSize,
                    )
                }
                CallControl(
                    FontAwesomeIcons.Solid.PhoneSlash,
                    stringResource(Res.string.call_leave),
                    onLeave,
                    CallControlStyle.Danger,
                    size = controlSize,
                )
            } else if (!LocalReadOnly.current) {
                JoinPill(
                    stringResource(if (elsewhere) Res.string.call_join_here else Res.string.call_join),
                    onJoin,
                )
            }
        }
    }
    if (picking && screens != null) {
        ScreenPickerDialog(
            load = screens.list,
            loadAudioApps = if (screens.oneApp()) screens.listAudioApps else null,
            saved = screens.savedQuality(),
            hardwareEncoding = screens.hardwareEncoding(),
            onPick = { device, app, quality ->
                picking = false
                screens.share(device, app, quality)
            },
            onDismiss = { picking = false },
        )
    }
}

/** Screen sharing for the call view: listing, sharing and watching (watching a screen is explicit, §12.4.4). */
class CallScreens(
    val list: suspend () -> List<MediaDevice>,
    val listAudioApps: suspend () -> List<AudioApp>,
    /** True when the share asks which app's sound to send along (the saved stream sound is one app). */
    val oneApp: () -> Boolean,
    /** The screen share quality saved as the default, where the share dialog starts. */
    val savedQuality: () -> StreamQuality,
    /** True when this device encodes video in hardware; the share dialog warns about the high choices otherwise. */
    val hardwareEncoding: () -> Boolean,
    val share: (MediaDeviceId, AudioAppId?, StreamQuality) -> Unit,
    val stop: () -> Unit,
    val watch: (AccountId) -> Unit,
    val stopWatching: (AccountId) -> Unit,
)

/**
 * The screens in the call, above the participants. With no focus, the streams this device watches are large and
 * whole; a popped-out one is a line, and the others are tiles in the participants' row (see [CallStrip]). Then a
 * "Watch stream" line for every other one, and our own share with who watches it.
 */
@Composable
private fun Streams(
    participants: List<CallParticipant>,
    current: CurrentCall,
    localId: AccountId?,
    names: Map<AccountId, String>,
    videos: CallVideos,
    screens: CallScreens,
    watched: Set<AccountId>,
    focus: VideoFocus,
) {
    val unknown = stringResource(Res.string.room_unknown_user)
    val streamers = participants.filter { it.streaming && it.account != localId }
    Column(
        Modifier.fillMaxWidth().padding(bottom = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        streamers.filter { it.account in watched }.forEach { streamer ->
            val key = CallVideoKey(streamer.account, SourceKind.SCREEN)
            val name = names[streamer.account] ?: unknown
            if (key in focus.poppedOut) {
                StreamLine(
                    stringResource(Res.string.call_share_popped_out, name),
                    stringResource(Res.string.call_video_bring_back),
                    YapButtonVariant.Secondary,
                    onAction = { focus.onBringBack(key) },
                    actionIcon = FontAwesomeIcons.Solid.Compress,
                )
            } else if (focus.stage == null) {
                FocusPanel(
                    key = key,
                    title = stringResource(Res.string.call_share_of, name),
                    video = videoFor(key, current, localId),
                    mirrored = false,
                    show = videos.show,
                    focus = focus,
                    stop = { screens.stopWatching(streamer.account) },
                )
            }
        }
        streamers.filter { it.account !in watched }.forEach { streamer ->
            StreamLine(
                stringResource(Res.string.call_share_live, names[streamer.account] ?: unknown),
                stringResource(Res.string.call_share_watch),
                YapButtonVariant.Primary,
                onAction = { screens.watch(streamer.account) },
                actionIcon = FontAwesomeIcons.Solid.Eye,
            )
        }
        current.self.published[SourceKind.SCREEN]?.let { source ->
            val watchers =
                participants.firstOrNull { it.account == localId }?.watchers?.get(SourceKind.SCREEN).orEmpty()
            val who = watchers.map { names[it] ?: unknown }.sorted()
            val text = if (who.isEmpty()) {
                stringResource(Res.string.call_share_yours)
            } else {
                stringResource(Res.string.call_share_yours_watched, who.joinToString(", "))
            }
            // A preview of what we send, shown only here; a new share starts hidden.
            var previewing by remember(source) { mutableStateOf(false) }
            if (previewing) {
                StreamPanel(
                    title = text,
                    live = true,
                    video = Video.Local(source),
                    show = videos.show,
                    mirrored = false,
                    onVideoClick = null,
                    actions = {
                        YapButton(
                            stringResource(Res.string.call_share_hide_preview),
                            { previewing = false },
                            variant = YapButtonVariant.Secondary,
                            compact = true,
                            icon = FontAwesomeIcons.Solid.EyeSlash,
                        )
                    },
                )
            }
            StreamLine(
                text,
                stringResource(Res.string.call_share_stop),
                YapButtonVariant.Danger,
                screens.stop,
                actionIcon = FontAwesomeIcons.Solid.Stop,
                secondary = if (previewing) null else stringResource(Res.string.call_share_preview) to {
                    previewing = true
                },
                secondaryIcon = FontAwesomeIcons.Solid.Eye,
            )
        }
    }
}

/**
 * A video shown large and whole: the LIVE badge (for a screen), its title and [actions] above, the video (or a wait)
 * below. A click on the video is [onVideoClick].
 */
@Composable
private fun StreamPanel(
    title: String,
    live: Boolean,
    video: Video?,
    show: ShowVideo,
    mirrored: Boolean,
    onVideoClick: (() -> Unit)?,
    actions: @Composable () -> Unit,
) {
    val colors = yapColors
    Column(Modifier.widthIn(max = 960.dp).fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            if (live) LiveBadge()
            BasicText(
                title,
                style = yapType.bodySmMedium.copy(color = colors.textDefault),
                modifier = Modifier.weight(1f).padding(start = if (live) 8.dp else 0.dp),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            actions()
        }
        Box(
            Modifier.fillMaxWidth().aspectRatio(16f / 9f)
                .clip(RoundedCornerShape(YapRadius.md)).background(Color.Black)
                .then(onVideoClick?.let { Modifier.clickable(role = Role.Button, onClick = it) } ?: Modifier),
            contentAlignment = Alignment.Center,
        ) {
            if (video != null) {
                VideoView(video, show, mirrored, Modifier.matchParentSize(), cropped = false)
            } else {
                BasicText(
                    stringResource(Res.string.call_share_waiting),
                    style = yapType.bodySm.copy(color = colors.textMuted),
                )
            }
        }
    }
}

/** A focusable video shown large; a click on it focuses it, and its buttons sit above it. */
@Composable
private fun FocusPanel(
    key: CallVideoKey,
    title: String,
    video: Video?,
    mirrored: Boolean,
    show: ShowVideo,
    focus: VideoFocus,
    stop: (() -> Unit)?,
) {
    StreamPanel(
        title = title,
        live = key.kind == SourceKind.SCREEN,
        video = video,
        show = show,
        mirrored = mirrored,
        onVideoClick = { focus.onFocus(key) },
        actions = { VideoButtons(key, focus, stop) },
    )
}

/** Full view, pop out (a screen only, and where the platform has windows) and [stop] when given. */
@Composable
private fun VideoButtons(key: CallVideoKey, focus: VideoFocus, stop: (() -> Unit)?) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        YapButton(
            stringResource(Res.string.call_video_full_view),
            { focus.onFullView(key) },
            variant = YapButtonVariant.Secondary,
            compact = true,
            icon = FontAwesomeIcons.Solid.Expand,
        )
        if (key.kind == SourceKind.SCREEN) {
            focus.onPopOut?.let { popOut ->
                YapButton(
                    stringResource(Res.string.call_video_pop_out),
                    { popOut(key) },
                    variant = YapButtonVariant.Secondary,
                    compact = true,
                    icon = FontAwesomeIcons.Solid.ExternalLinkAlt,
                )
            }
        }
        stop?.let {
            YapButton(
                stringResource(Res.string.call_share_stop_watching),
                it,
                variant = YapButtonVariant.Secondary,
                compact = true,
                icon = FontAwesomeIcons.Solid.EyeSlash,
            )
        }
    }
}

/** A watched screen as a small 16:9 tile beside the stage: its LIVE badge and name; a click focuses it. */
@Composable
private fun ScreenTile(name: String, tileWidth: Dp, video: Video?, show: ShowVideo, onClick: () -> Unit) {
    val colors = yapColors
    Box(
        Modifier.width(tileWidth).aspectRatio(16f / 9f)
            .clip(RoundedCornerShape(YapRadius.md)).background(Color.Black)
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (video != null) VideoView(video, show, mirrored = false, Modifier.matchParentSize())
        Box(Modifier.align(Alignment.TopStart).padding(8.dp)) { LiveBadge() }
        BasicText(
            name,
            style = yapType.bodyXsMedium.copy(color = Color.White),
            modifier = Modifier.align(Alignment.BottomStart).padding(8.dp)
                .clip(RoundedCornerShape(YapRadius.sm)).background(colors.scrim)
                .padding(horizontal = 8.dp, vertical = 3.dp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * The call view's focus: the [stage] (the focused video, when it is on screen here), the screens in their own
 * windows, and what a video's clicks and buttons do.
 */
private class VideoFocus(
    val stage: CallVideoKey?,
    val poppedOut: Set<CallVideoKey>,
    val onFocus: (CallVideoKey) -> Unit,
    val onFullView: (CallVideoKey) -> Unit,
    val onPopOut: ((CallVideoKey) -> Unit)?,
    val onBringBack: (CallVideoKey) -> Unit,
)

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

/** One line about a stream: the LIVE badge, what it is, and its button. */
@Composable
private fun StreamLine(
    text: String,
    action: String,
    variant: YapButtonVariant,
    onAction: () -> Unit,
    actionIcon: ImageVector? = null,
    secondary: Pair<String, () -> Unit>? = null,
    secondaryIcon: ImageVector? = null,
) {
    val colors = yapColors
    Row(
        Modifier.widthIn(max = 960.dp).fillMaxWidth()
            .clip(RoundedCornerShape(YapRadius.sm)).background(colors.bgRaised)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LiveBadge()
        BasicText(
            text,
            style = yapType.bodySm.copy(color = colors.textDefault),
            modifier = Modifier.weight(1f).padding(horizontal = 10.dp),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        secondary?.let { (label, onClick) ->
            YapButton(label, onClick, variant = YapButtonVariant.Secondary, compact = true, icon = secondaryIcon)
            Spacer(Modifier.width(8.dp))
        }
        YapButton(action, onAction, variant = variant, compact = true, icon = actionIcon)
    }
}

/** The red LIVE pill of a participant sharing their screen. */
@Composable
internal fun LiveBadge() {
    BasicText(
        stringResource(Res.string.call_share_live_badge),
        style = yapType.bodyXsMedium.copy(color = Color.White),
        modifier = Modifier.clip(RoundedCornerShape(YapRadius.xs)).background(yapColors.danger)
            .padding(horizontal = 6.dp, vertical = 1.dp),
    )
}

/** How the call view gets video and tells the core which cameras it shows. */
class CallVideos(
    val show: ShowVideo,
    val onShow: (Set<AccountId>) -> Unit,
    /** Our own camera shows us as a mirror would; a phone's back camera shows what others see. */
    val selfMirrored: Boolean,
    /** Changes between a phone's front and back camera; null where there is nothing to change to. */
    val onSwitchCamera: (() -> Unit)?,
)

/**
 * A participant as a 16:9 tile, shown for everyone once anyone in the call has a camera on: their video, or their
 * avatar while there is none (camera off, or its first frame on the way). The name sits bottom-left.
 */
@Composable
private fun VideoTile(
    participant: CallParticipant,
    names: Map<AccountId, String>,
    tileWidth: Dp,
    video: Video?,
    show: ShowVideo,
    mirrored: Boolean,
    speaking: Boolean,
    /** A click on the video focuses it; a tile with no video takes no click. */
    onFocus: () -> Unit,
    onSwitchCamera: (() -> Unit)?,
) {
    val colors = yapColors
    val name = names[participant.account] ?: stringResource(Res.string.room_unknown_user)
    val ring by animateColorAsState(if (speaking) colors.statusOnline else Color.Transparent)
    Box(
        Modifier.width(tileWidth).aspectRatio(16f / 9f)
            .clip(RoundedCornerShape(YapRadius.md)).background(colors.bgRaised)
            .border(3.dp, ring, RoundedCornerShape(YapRadius.md))
            .then(if (video != null) Modifier.clickable(role = Role.Button, onClick = onFocus) else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        YapAvatar(participant.account, name, size = PARTICIPANT_AVATAR)
        if (video != null) VideoView(video, show, mirrored, Modifier.matchParentSize())
        onSwitchCamera?.let {
            YapIconButton(
                FontAwesomeIcons.Solid.SyncAlt,
                stringResource(Res.string.call_camera_switch),
                it,
                Modifier.align(Alignment.TopEnd).padding(4.dp).clip(CircleShape).background(colors.scrim),
                size = 18.dp,
                tint = Color.White,
                padding = (TOUCH_CONTROL - 18.dp) / 2,
            )
        }
        Row(
            Modifier.align(Alignment.BottomStart).padding(8.dp)
                .clip(RoundedCornerShape(YapRadius.sm)).background(colors.scrim)
                .padding(horizontal = 8.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (participant.muted) {
                Icon(
                    FontAwesomeIcons.Solid.MicrophoneSlash,
                    stringResource(Res.string.call_unmute),
                    Modifier.size(11.dp).padding(end = 1.dp),
                    colors.danger,
                )
                Spacer(Modifier.width(5.dp))
            }
            BasicText(
                name,
                style = yapType.bodyXsMedium.copy(color = Color.White),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** The status line, with the call's running time once someone is in it. */
@Composable
private fun CallStatus(status: StringResource, since: Instant?, alarming: Boolean) {
    val label = stringResource(status)
    val text = if (since == null) label else stringResource(Res.string.call_status_with_time, label, elapsed(since))
    BasicText(
        text,
        style = yapType.bodySm.copy(color = if (alarming) yapColors.danger else yapColors.textSubtle),
        modifier = Modifier.padding(top = 12.dp),
    )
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

@Composable
private fun ParticipantTile(
    participant: CallParticipant,
    names: Map<AccountId, String>,
    speaking: Boolean,
    connection: PeerConnectionState?,
    mutedForMe: Boolean,
    menuEnabled: Boolean,
    onToggleUserMuted: () -> Unit,
    volume: Double,
    streamVolume: Double,
    onUserVolume: (Double) -> Unit,
    onStreamVolume: (Double) -> Unit,
) {
    val colors = yapColors
    val name = names[participant.account] ?: stringResource(Res.string.room_unknown_user)
    val ring by animateColorAsState(if (speaking) colors.statusOnline else Color.Transparent)
    // One menu for both inputs: a popup at a right-click, a sheet on a long-press.
    val menuItems = listOf(
        ContextMenuItem(
            if (mutedForMe) FontAwesomeIcons.Solid.VolumeUp else FontAwesomeIcons.Solid.VolumeMute,
            stringResource(if (mutedForMe) Res.string.call_unmute_for_me else Res.string.call_mute_for_me),
            onClick = onToggleUserMuted,
        ),
    )
    val userVolumeLabel = stringResource(Res.string.call_user_volume)
    val streamVolumeLabel = stringResource(Res.string.call_stream_volume)
    val menuHeader: @Composable (dismiss: () -> Unit) -> Unit = { _ ->
        Column {
            VolumeSlider(userVolumeLabel, volume, onUserVolume)
            if (participant.streaming) VolumeSlider(streamVolumeLabel, streamVolume, onStreamVolume)
        }
    }
    // The tile recomposes as the speaking ring animates; the press detector must not restart, and an open sheet
    // follows the current mute and volume.
    YapActionMenuArea(
        items = menuItems,
        modifier = Modifier.width(88.dp),
        header = menuHeader,
        enabled = menuEnabled,
        contentAlignment = Alignment.TopCenter,
    ) { _ ->
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box {
            // The ring's space is always there, so a tile that starts speaking does not shift the strip.
            Box(
                Modifier.border(3.dp, ring, CircleShape).padding(4.dp)
                    .alpha(if (connection == PeerConnectionState.CONNECTED || connection == null) 1f else 0.45f),
            ) {
                YapAvatar(participant.account, name, size = PARTICIPANT_AVATAR)
            }
            when {
                participant.deafened -> Badge(
                    FontAwesomeIcons.Solid.Headphones,
                    stringResource(Res.string.call_undeafen),
                    colors.danger,
                    Modifier.align(Alignment.BottomEnd),
                    slashed = true,
                )

                participant.muted -> Badge(
                    FontAwesomeIcons.Solid.MicrophoneSlash,
                    stringResource(Res.string.call_unmute),
                    colors.danger,
                    Modifier.align(Alignment.BottomEnd),
                )
            }
            if (mutedForMe) {
                Badge(
                    FontAwesomeIcons.Solid.VolumeMute,
                    stringResource(Res.string.call_muted_for_me),
                    colors.textMuted,
                    Modifier.align(Alignment.BottomStart),
                )
            }
            if (participant.streaming) {
                Box(Modifier.align(Alignment.TopStart)) { LiveBadge() }
            }
            when (connection) {
                PeerConnectionState.CONNECTING -> Badge(
                    FontAwesomeIcons.Solid.Signal,
                    stringResource(Res.string.call_peer_connecting),
                    colors.warning,
                    Modifier.align(Alignment.TopEnd),
                )

                PeerConnectionState.FAILED -> Badge(
                    FontAwesomeIcons.Solid.ExclamationTriangle,
                    stringResource(Res.string.call_peer_failed),
                    colors.danger,
                    Modifier.align(Alignment.TopEnd),
                )

                PeerConnectionState.CONNECTED, null -> Unit
            }
        }
            BasicText(
                name,
                style = yapType.bodySmMedium.copy(color = if (speaking) colors.textStrong else colors.textSubtle),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 6.dp),
            )
        }
    }
}

/**
 * A 0 to 200 % volume slider with its label and percentage. The dragged value is held here and saved once the
 * drag ends; [saved] is the value the prefs hold and takes over again when it changes.
 */
@Composable
internal fun VolumeSlider(label: String, saved: Double, onSave: (Double) -> Unit) {
    val colors = yapColors
    var dragging by remember { mutableStateOf<Float?>(null) }
    LaunchedEffect(saved) { dragging = null }
    val shown = dragging ?: saved.toFloat()
    Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            BasicText(
                label.uppercase(),
                style = yapType.headingXs.copy(color = colors.textMuted),
                modifier = Modifier.weight(1f),
            )
            BasicText(
                stringResource(Res.string.call_volume_percent, (shown * 100).roundToInt()),
                style = yapType.bodySmMedium.copy(color = colors.textDefault),
            )
        }
        Slider(
            value = shown,
            onValueChange = { dragging = it },
            onValueChangeFinished = { dragging?.let { onSave(it.toDouble()) } },
            valueRange = 0f..2f,
            colors = SliderDefaults.colors(
                thumbColor = colors.brand,
                activeTrackColor = colors.brand,
                inactiveTrackColor = colors.borderNormal,
            ),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/** A small round status icon pinned to an avatar's edge, cut out of the background by a ring of it. */
@Composable
private fun Badge(
    icon: ImageVector,
    description: String,
    tint: Color,
    modifier: Modifier = Modifier,
    slashed: Boolean = false,
) {
    val colors = yapColors
    Box(
        modifier.size(BADGE).border(2.dp, colors.bgApp, CircleShape).clip(CircleShape).background(colors.bgRaised),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, description, Modifier.size(11.dp).slash(slashed, tint), tint)
    }
}

/** Strikes the content through, top-left to bottom-right, when [on]; Font Awesome has no slashed headphones. */
private fun Modifier.slash(on: Boolean, color: Color): Modifier =
    if (!on) {
        this
    } else {
        drawWithContent {
            drawContent()
            drawLine(
                color,
                Offset(size.width * 0.05f, size.height * 0.05f),
                Offset(size.width * 0.95f, size.height * 0.95f),
                strokeWidth = size.minDimension * 0.14f,
                cap = StrokeCap.Round,
            )
        }
    }

@Composable
fun MuteControl(self: SelfCallState, onMute: () -> Unit, size: Dp) {
    CallControl(
        if (self.muted) FontAwesomeIcons.Solid.MicrophoneSlash else FontAwesomeIcons.Solid.Microphone,
        stringResource(if (self.muted) Res.string.call_unmute else Res.string.call_mute),
        onMute,
        if (self.muted) CallControlStyle.Toggled else CallControlStyle.Neutral,
        size = size,
    )
}

@Composable
fun CameraControl(self: SelfCallState, onCamera: () -> Unit, size: Dp) {
    val on = SourceKind.CAMERA in self.published
    CallControl(
        if (on) FontAwesomeIcons.Solid.Video else FontAwesomeIcons.Solid.VideoSlash,
        stringResource(if (on) Res.string.call_camera_off else Res.string.call_camera_on),
        onCamera,
        if (on) CallControlStyle.Active else CallControlStyle.Neutral,
        size = size,
    )
}

@Composable
fun DeafenControl(self: SelfCallState, onDeafen: () -> Unit, size: Dp) {
    CallControl(
        FontAwesomeIcons.Solid.Headphones,
        stringResource(if (self.deafened) Res.string.call_undeafen else Res.string.call_deafen),
        onDeafen,
        if (self.deafened) CallControlStyle.Toggled else CallControlStyle.Neutral,
        size = size,
        slashed = self.deafened,
    )
}

/** A round call button that lightens on hover; [style] carries its meaning, so it needs no label. */
@Composable
fun CallControl(
    icon: ImageVector,
    description: String,
    onClick: () -> Unit,
    style: CallControlStyle,
    size: Dp,
    slashed: Boolean = false,
) {
    val colors = yapColors
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val (background, hoverBackground, tint) = when (style) {
        CallControlStyle.Neutral -> Triple(colors.bgSurfaceHighest, colors.bgAccent, colors.textDefault)
        CallControlStyle.Active -> Triple(colors.textStrong, colors.textSubtle, colors.bgApp)
        CallControlStyle.Toggled -> Triple(
            colors.danger.copy(alpha = 0.18f),
            colors.danger.copy(alpha = 0.28f),
            colors.danger
        )

        CallControlStyle.Danger -> Triple(colors.danger, colors.dangerHover, Color.White)
        CallControlStyle.Positive -> Triple(colors.statusOnline, colors.statusOnline.copy(alpha = 0.85f), Color.White)
    }
    val fill by animateColorAsState(if (hovered) hoverBackground else background)
    YapTooltip(description) {
        Box(
            Modifier.size(size).clip(CircleShape).background(fill)
                .hoverable(interaction)
                .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, description, Modifier.size(size * 0.4f).slash(slashed, tint), tint)
        }
    }
}

/** The green "Join call" pill. */
@Composable
private fun JoinPill(label: String, onClick: () -> Unit) {
    val colors = yapColors
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val fill by animateColorAsState(if (hovered) colors.statusOnline.copy(alpha = 0.85f) else colors.statusOnline)
    Row(
        Modifier.clip(RoundedCornerShape(50)).background(fill)
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(FontAwesomeIcons.Solid.Phone, null, Modifier.size(14.dp), Color.White)
        Spacer(Modifier.width(8.dp))
        BasicText(label, style = yapType.bodySmMedium.copy(color = Color.White))
    }
}
