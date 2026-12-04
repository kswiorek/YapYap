package org.yapyap.gui.screens.shell

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Desktop
import compose.icons.fontawesomeicons.solid.ExclamationTriangle
import compose.icons.fontawesomeicons.solid.Headphones
import compose.icons.fontawesomeicons.solid.Microphone
import compose.icons.fontawesomeicons.solid.MicrophoneSlash
import compose.icons.fontawesomeicons.solid.Phone
import compose.icons.fontawesomeicons.solid.PhoneSlash
import compose.icons.fontawesomeicons.solid.Signal
import compose.icons.fontawesomeicons.solid.Video
import compose.icons.fontawesomeicons.solid.VideoSlash
import compose.icons.fontawesomeicons.solid.VolumeMute
import compose.icons.fontawesomeicons.solid.VolumeUp
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.Avatar
import org.yapyap.gui.components.ContextMenuItem
import org.yapyap.gui.components.ScrimOverlay
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.components.YapContextMenu
import org.yapyap.gui.components.YapDialogCard
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.media.ShowVideo
import org.yapyap.gui.media.Video
import org.yapyap.gui.media.VideoView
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
import org.yapyap.orchestrator.runtime.call.PeerConnectionState
import org.yapyap.orchestrator.runtime.call.RoomCall
import org.yapyap.orchestrator.runtime.call.SelfCallState
import org.yapyap.orchestrator.runtime.call.SourceKind
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.call_accept
import yapyap.composeapp.generated.resources.call_calling
import yapyap.composeapp.generated.resources.call_camera_off
import yapyap.composeapp.generated.resources.call_camera_on
import yapyap.composeapp.generated.resources.call_connected
import yapyap.composeapp.generated.resources.call_connecting
import yapyap.composeapp.generated.resources.call_connection_failed
import yapyap.composeapp.generated.resources.call_deafen
import yapyap.composeapp.generated.resources.call_decline
import yapyap.composeapp.generated.resources.call_in_progress
import yapyap.composeapp.generated.resources.call_incoming_from
import yapyap.composeapp.generated.resources.call_incoming_title
import yapyap.composeapp.generated.resources.call_join
import yapyap.composeapp.generated.resources.call_join_here
import yapyap.composeapp.generated.resources.call_leave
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
import yapyap.composeapp.generated.resources.call_share_preview
import yapyap.composeapp.generated.resources.call_share_start
import yapyap.composeapp.generated.resources.call_share_stop
import yapyap.composeapp.generated.resources.call_share_stop_watching
import yapyap.composeapp.generated.resources.call_share_waiting
import yapyap.composeapp.generated.resources.call_share_watch
import yapyap.composeapp.generated.resources.call_share_yours
import yapyap.composeapp.generated.resources.call_share_yours_watched
import yapyap.composeapp.generated.resources.call_start
import yapyap.composeapp.generated.resources.call_status_with_time
import yapyap.composeapp.generated.resources.call_undeafen
import yapyap.composeapp.generated.resources.call_unmute
import yapyap.composeapp.generated.resources.call_unmute_for_me
import yapyap.composeapp.generated.resources.call_voice_empty
import yapyap.composeapp.generated.resources.room_unknown_user
import kotlin.math.roundToInt
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private val PARTICIPANT_AVATAR = 64.dp
private val BADGE = 22.dp
private val VIDEO_TILE_WIDTH = 320.dp

/** How a round call control looks: [Toggled] is a muted mic or deafened headphones. */
private enum class CallControlStyle { Neutral, Active, Toggled, Danger, Positive }

/**
 * A room's call under its chat header, like Discord's DM call panel: who is in it, with their mute and deafen
 * badges, and this device's controls. Shown while the room has a live call, and always in a voice channel, where
 * it is the channel's view of who sits there. While this device is in the call, tiles show speaking rings and
 * how the direct connection to each peer stands, and right-clicking another participant offers a mute for this
 * user only. Once anyone has a camera on, everyone shows as a video tile, and the cameras on screen are watched.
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
    videos: CallVideos,
    /** Null hides screen sharing (no `screenShare` capability). */
    screens: CallScreens?,
    onJoin: () -> Unit,
    onLeave: () -> Unit,
    onMute: () -> Unit,
    onDeafen: () -> Unit,
    /** Null hides the camera button (no `video` capability). */
    onCamera: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val colors = yapColors
    val participants = call?.participants.orEmpty()
    val inThisCall = current?.roomId == roomId
    val activeSpeaking = if (inThisCall) speaking else Speaking.NONE
    val connections = if (inThisCall) accountConnections(current.peers) else emptyMap()
    val elsewhere = !inThisCall && participants.any { it.account == localId }
    // Cameras are watched while this view shows them (design §12.4.4), and no longer once it goes away.
    val cameras = if (inThisCall) participants.filter { it.camera && it.account != localId }.map { it.account }.toSet() else emptySet()
    LaunchedEffect(cameras) { videos.onShow(cameras) }
    DisposableEffect(Unit) { onDispose { videos.onShow(emptySet()) } }
    val shownVideos = participants.associate { participant ->
        participant.account to if (!inThisCall || !participant.camera) {
            null
        } else if (participant.account == localId) {
            current.self.published[SourceKind.CAMERA]?.let(Video::Local)
        } else {
            current.peers.filter { it.account == participant.account }
                .firstNotNullOfOrNull { it.streams[SourceKind.CAMERA] }?.let(Video::Remote)
        }
    }
    val anyVideo = inThisCall && participants.any { it.camera }
    var picking by remember { mutableStateOf(false) }
    val status = when {
        inThisCall && participants.all { it.account == localId } -> Res.string.call_calling
        elsewhere -> Res.string.call_other_device
        participants.isEmpty() -> Res.string.call_voice_empty
        else -> Res.string.call_in_progress
    }
    Column(
        modifier.fillMaxWidth().background(colors.bgApp).padding(horizontal = 16.dp, vertical = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (inThisCall && screens != null) {
            Streams(participants, current, localId, names, videos, screens)
        }
        if (participants.isNotEmpty()) {
            Row(
                Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                participants.forEach { participant ->
                    val isSelf = participant.account == localId
                    if (anyVideo) {
                        VideoTile(
                            participant = participant,
                            names = names,
                            video = shownVideos[participant.account],
                            show = videos.show,
                            mirrored = isSelf,
                            speaking = (isSelf && activeSpeaking.self) || participant.account in activeSpeaking.accounts,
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
                    )
                }
            }
        }
        CallStatus(status, call?.since?.takeIf { participants.isNotEmpty() && !elsewhere })
        Row(
            Modifier.padding(top = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (inThisCall) {
                MuteControl(current.self, onMute, size = 44.dp)
                DeafenControl(current.self, onDeafen, size = 44.dp)
                onCamera?.let { CameraControl(current.self, it, size = 44.dp) }
                screens?.let {
                    val sharing = SourceKind.SCREEN in current.self.published
                    CallControl(
                        FontAwesomeIcons.Solid.Desktop,
                        stringResource(if (sharing) Res.string.call_share_stop else Res.string.call_share_start),
                        { if (sharing) it.stop() else picking = true },
                        if (sharing) CallControlStyle.Active else CallControlStyle.Neutral,
                        size = 44.dp,
                    )
                }
                CallControl(
                    FontAwesomeIcons.Solid.PhoneSlash,
                    stringResource(Res.string.call_leave),
                    onLeave,
                    CallControlStyle.Danger,
                    size = 44.dp,
                )
            } else {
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
            onPick = { device, app ->
                picking = false
                screens.share(device, app)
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
    val share: (MediaDeviceId, AudioAppId?) -> Unit,
    val stop: () -> Unit,
    val watch: (AccountId) -> Unit,
    val stopWatching: (AccountId) -> Unit,
)

/**
 * The screens in the call, above the participants: the streams this device watches, large and whole, then a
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
) {
    val unknown = stringResource(Res.string.room_unknown_user)
    val watched = current.self.watching.filterValues { SourceKind.SCREEN in it }.keys
    val streamers = participants.filter { it.streaming && it.account != localId }
    Column(
        Modifier.fillMaxWidth().padding(bottom = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        streamers.filter { it.account in watched }.forEach { streamer ->
            val video = current.peers.filter { it.account == streamer.account }
                .firstNotNullOfOrNull { it.streams[SourceKind.SCREEN] }?.let(Video::Remote)
            StreamPanel(
                stringResource(Res.string.call_share_of, names[streamer.account] ?: unknown),
                stringResource(Res.string.call_share_stop_watching),
                { screens.stopWatching(streamer.account) },
                video,
                videos.show,
            )
        }
        streamers.filter { it.account !in watched }.forEach { streamer ->
            StreamLine(
                stringResource(Res.string.call_share_live, names[streamer.account] ?: unknown),
                stringResource(Res.string.call_share_watch),
                YapButtonVariant.Primary,
                onAction = { screens.watch(streamer.account) },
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
                    text,
                    stringResource(Res.string.call_share_hide_preview),
                    { previewing = false },
                    Video.Local(source),
                    videos.show,
                )
            }
            StreamLine(
                text,
                stringResource(Res.string.call_share_stop),
                YapButtonVariant.Danger,
                screens.stop,
                secondary = if (previewing) null else stringResource(Res.string.call_share_preview) to {
                    previewing = true
                },
            )
        }
    }
}

/** A stream shown large and whole: the LIVE badge, its title and button above, the video (or a wait) below. */
@Composable
private fun StreamPanel(
    title: String,
    action: String,
    onAction: () -> Unit,
    video: Video?,
    show: ShowVideo,
) {
    val colors = yapColors
    Column(Modifier.widthIn(max = 960.dp).fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            LiveBadge()
            BasicText(
                title,
                style = yapType.bodySmMedium.copy(color = colors.textDefault),
                modifier = Modifier.weight(1f).padding(start = 8.dp),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            YapButton(action, onAction, variant = YapButtonVariant.Secondary, compact = true)
        }
        Box(
            Modifier.fillMaxWidth().aspectRatio(16f / 9f)
                .clip(RoundedCornerShape(YapRadius.md)).background(Color.Black),
            contentAlignment = Alignment.Center,
        ) {
            if (video != null) {
                VideoView(video, show, mirrored = false, Modifier.matchParentSize(), cropped = false)
            } else {
                BasicText(
                    stringResource(Res.string.call_share_waiting),
                    style = yapType.bodySm.copy(color = colors.textMuted),
                )
            }
        }
    }
}

/** One line about a stream: the LIVE badge, what it is, and its button. */
@Composable
private fun StreamLine(
    text: String,
    action: String,
    variant: YapButtonVariant,
    onAction: () -> Unit,
    secondary: Pair<String, () -> Unit>? = null,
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
            YapButton(label, onClick, variant = YapButtonVariant.Secondary, compact = true)
            Spacer(Modifier.width(8.dp))
        }
        YapButton(action, onAction, variant = variant, compact = true)
    }
}

/** The red LIVE pill of a participant sharing their screen. */
@Composable
private fun LiveBadge() {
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
)

/**
 * A participant as a 16:9 tile, shown for everyone once anyone in the call has a camera on: their video, or their
 * avatar while there is none (camera off, or its first frame on the way). The name sits bottom-left.
 */
@Composable
private fun VideoTile(
    participant: CallParticipant,
    names: Map<AccountId, String>,
    video: Video?,
    show: ShowVideo,
    mirrored: Boolean,
    speaking: Boolean,
) {
    val colors = yapColors
    val name = names[participant.account] ?: stringResource(Res.string.room_unknown_user)
    val ring by animateColorAsState(if (speaking) colors.statusOnline else Color.Transparent)
    Box(
        Modifier.width(VIDEO_TILE_WIDTH).aspectRatio(16f / 9f)
            .clip(RoundedCornerShape(YapRadius.md)).background(colors.bgRaised)
            .border(3.dp, ring, RoundedCornerShape(YapRadius.md)),
        contentAlignment = Alignment.Center,
    ) {
        Avatar(participant.account, name, size = PARTICIPANT_AVATAR)
        if (video != null) VideoView(video, show, mirrored, Modifier.matchParentSize())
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
private fun CallStatus(status: StringResource, since: Instant?) {
    val label = stringResource(status)
    val text = if (since == null) label else stringResource(Res.string.call_status_with_time, label, elapsed(since))
    BasicText(
        text,
        style = yapType.bodySm.copy(color = yapColors.textSubtle),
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
) {
    val colors = yapColors
    val name = names[participant.account] ?: stringResource(Res.string.room_unknown_user)
    var menuAt by remember { mutableStateOf<IntOffset?>(null) }
    val ring by animateColorAsState(if (speaking) colors.statusOnline else Color.Transparent)
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.width(88.dp).then(
            if (menuEnabled) {
                Modifier.onSecondaryPress { position ->
                    menuAt = IntOffset(position.x.roundToInt(), position.y.roundToInt())
                    true
                }
            } else {
                Modifier
            },
        ),
    ) {
        Box {
            // The ring's space is always there, so a tile that starts speaking does not shift the strip.
            Box(
                Modifier.border(3.dp, ring, CircleShape).padding(4.dp)
                    .alpha(if (connection == PeerConnectionState.CONNECTED || connection == null) 1f else 0.45f),
            ) {
                Avatar(participant.account, name, size = PARTICIPANT_AVATAR)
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
        menuAt?.let { at ->
            YapContextMenu(
                offset = at,
                items = listOf(
                    ContextMenuItem(
                        if (mutedForMe) FontAwesomeIcons.Solid.VolumeUp else FontAwesomeIcons.Solid.VolumeMute,
                        stringResource(if (mutedForMe) Res.string.call_unmute_for_me else Res.string.call_mute_for_me),
                        onClick = onToggleUserMuted,
                    ),
                ),
                onDismiss = { menuAt = null },
            )
        }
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
private fun MuteControl(self: SelfCallState, onMute: () -> Unit, size: Dp) {
    CallControl(
        if (self.muted) FontAwesomeIcons.Solid.MicrophoneSlash else FontAwesomeIcons.Solid.Microphone,
        stringResource(if (self.muted) Res.string.call_unmute else Res.string.call_mute),
        onMute,
        if (self.muted) CallControlStyle.Toggled else CallControlStyle.Neutral,
        size = size,
    )
}

@Composable
private fun CameraControl(self: SelfCallState, onCamera: () -> Unit, size: Dp) {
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
private fun DeafenControl(self: SelfCallState, onDeafen: () -> Unit, size: Dp) {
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
private fun CallControl(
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
    Box(
        Modifier.size(size).clip(CircleShape).background(fill)
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, description, Modifier.size(size * 0.4f).slash(slashed, tint), tint)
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

/**
 * The call this device is in, pinned above the user panel like Discord's "Voice Connected" card: how the
 * connections stand, the room (clicking it opens the room), mute, deafen and hanging up.
 */
@Composable
fun CallBar(
    roomTitle: String,
    call: CurrentCall,
    onOpenRoom: () -> Unit,
    onMute: () -> Unit,
    onDeafen: () -> Unit,
    /** Null hides the camera button (no `video` capability). */
    onCamera: (() -> Unit)?,
    onLeave: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = yapColors
    val states = call.peers.map { it.connection }
    val (status, statusColor) = when {
        PeerConnectionState.FAILED in states -> Res.string.call_connection_failed to colors.danger
        PeerConnectionState.CONNECTING in states -> Res.string.call_connecting to colors.warning
        else -> Res.string.call_connected to colors.positive
    }
    Column(
        modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp)
            .clip(RoundedCornerShape(YapRadius.sm)).background(colors.bgRaised)
            .padding(horizontal = 10.dp, vertical = 8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(FontAwesomeIcons.Solid.Signal, null, Modifier.size(14.dp), statusColor)
            Column(Modifier.weight(1f).padding(start = 8.dp)) {
                BasicText(
                    stringResource(status),
                    style = yapType.bodySmMedium.copy(color = statusColor),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                RoomLink(roomTitle, onOpenRoom)
            }
            YapIconButton(
                FontAwesomeIcons.Solid.PhoneSlash,
                stringResource(Res.string.call_leave),
                onLeave,
                size = 16.dp,
                tint = colors.danger,
            )
        }
        Row(
            Modifier.fillMaxWidth().padding(top = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        ) {
            MuteControl(call.self, onMute, size = 34.dp)
            DeafenControl(call.self, onDeafen, size = 34.dp)
            onCamera?.let { CameraControl(call.self, it, size = 34.dp) }
        }
    }
}

/** The call's room, muted until hovered; clicking opens it. */
@Composable
private fun RoomLink(title: String, onClick: () -> Unit) {
    val colors = yapColors
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    BasicText(
        title,
        style = yapType.bodyXs.copy(
            color = if (hovered) colors.textDefault else colors.textMuted,
            textDecoration = if (hovered) TextDecoration.Underline else null,
        ),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick),
    )
}

/**
 * A call ringing on this device (docs/av/design.md §5): accept joins it, decline (or Esc) stops it ringing
 * here only. The caller's avatar pulses while it rings.
 */
@Composable
fun IncomingCallDialog(
    roomTitle: String,
    caller: String,
    callerId: AccountId?,
    onAccept: () -> Unit,
    onDecline: () -> Unit,
) {
    val colors = yapColors
    ScrimOverlay(onDismiss = onDecline, maxContentWidth = 320.dp, onConfirm = onAccept) {
        YapDialogCard {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                if (callerId != null) {
                    Box(Modifier.padding(top = 8.dp).ringPulse(colors.statusOnline)) {
                        Avatar(callerId, caller, size = 88.dp)
                    }
                }
                BasicText(
                    stringResource(Res.string.call_incoming_title),
                    style = yapType.headingMd.copy(color = colors.textStrong),
                    modifier = Modifier.padding(top = 20.dp),
                )
                BasicText(
                    stringResource(Res.string.call_incoming_from, caller),
                    style = yapType.bodySm.copy(color = colors.textSubtle),
                    modifier = Modifier.padding(top = 4.dp),
                )
                BasicText(
                    roomTitle,
                    style = yapType.bodyXs.copy(color = colors.textMuted),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp),
                )
                Row(Modifier.padding(top = 24.dp), horizontalArrangement = Arrangement.spacedBy(40.dp)) {
                    LabelledControl(stringResource(Res.string.call_decline)) {
                        CallControl(
                            FontAwesomeIcons.Solid.PhoneSlash,
                            stringResource(Res.string.call_decline),
                            onDecline,
                            CallControlStyle.Danger,
                            size = 52.dp,
                        )
                    }
                    LabelledControl(stringResource(Res.string.call_accept)) {
                        CallControl(
                            FontAwesomeIcons.Solid.Phone,
                            stringResource(Res.string.call_accept),
                            onAccept,
                            CallControlStyle.Positive,
                            size = 52.dp,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun LabelledControl(label: String, control: @Composable () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        control()
        BasicText(
            label,
            style = yapType.bodyXs.copy(color = yapColors.textSubtle),
            modifier = Modifier.padding(top = 6.dp),
        )
    }
}

/** Rings of [color] spreading out from behind the content and fading, over and over, like a phone ringing. */
@Composable
private fun Modifier.ringPulse(color: Color): Modifier {
    val transition = rememberInfiniteTransition()
    val progress by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1400, easing = LinearEasing), RepeatMode.Restart),
    )
    return drawBehind {
        val base = size.minDimension / 2
        for (offset in listOf(0f, 0.5f)) {
            val p = (progress + offset) % 1f
            drawCircle(color.copy(alpha = 0.35f * (1f - p)), radius = base * (1f + 0.45f * p))
        }
    }
}

/** The header's call button: starts the room's call, or joins it when one is live. */
@Composable
fun StartCallButton(onClick: () -> Unit) {
    YapIconButton(FontAwesomeIcons.Solid.Phone, stringResource(Res.string.call_start), onClick, size = 20.dp)
}
