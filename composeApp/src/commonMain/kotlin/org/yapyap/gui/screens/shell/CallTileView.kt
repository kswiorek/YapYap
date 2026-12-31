package org.yapyap.gui.screens.shell

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Desktop
import compose.icons.fontawesomeicons.solid.ExclamationTriangle
import compose.icons.fontawesomeicons.solid.Expand
import compose.icons.fontawesomeicons.solid.Eye
import compose.icons.fontawesomeicons.solid.EyeSlash
import compose.icons.fontawesomeicons.solid.Headphones
import compose.icons.fontawesomeicons.solid.MicrophoneSlash
import compose.icons.fontawesomeicons.solid.Signal
import compose.icons.fontawesomeicons.solid.Stop
import compose.icons.fontawesomeicons.solid.SyncAlt
import compose.icons.fontawesomeicons.solid.Times
import compose.icons.fontawesomeicons.solid.VolumeMute
import compose.icons.fontawesomeicons.solid.VolumeUp
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.ContextMenuItem
import org.yapyap.gui.components.PictureButton
import org.yapyap.gui.components.TurnButtons
import org.yapyap.gui.components.YapActionMenuArea
import org.yapyap.gui.components.YapAvatar
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.components.YapFilledIconButton
import org.yapyap.gui.components.pictureDisc
import org.yapyap.gui.media.ShowVideo
import org.yapyap.gui.media.Turn
import org.yapyap.gui.media.Video
import org.yapyap.gui.media.VideoView
import org.yapyap.gui.platform.touchInput
import org.yapyap.gui.state.CallTile
import org.yapyap.gui.state.CallTileContent
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.call.CallParticipant
import org.yapyap.protocol.AccountId
import org.yapyap.routing.router.PeerConnectionState
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.call_camera_switch
import yapyap.composeapp.generated.resources.call_deafened
import yapyap.composeapp.generated.resources.call_mute_for_me
import yapyap.composeapp.generated.resources.call_muted
import yapyap.composeapp.generated.resources.call_muted_for_me
import yapyap.composeapp.generated.resources.call_peer_connecting
import yapyap.composeapp.generated.resources.call_peer_failed
import yapyap.composeapp.generated.resources.call_share_hide_preview
import yapyap.composeapp.generated.resources.call_share_live_badge
import yapyap.composeapp.generated.resources.call_share_of
import yapyap.composeapp.generated.resources.call_share_preview
import yapyap.composeapp.generated.resources.call_share_stop
import yapyap.composeapp.generated.resources.call_share_stop_watching
import yapyap.composeapp.generated.resources.call_share_waiting
import yapyap.composeapp.generated.resources.call_share_watch
import yapyap.composeapp.generated.resources.call_share_yours
import yapyap.composeapp.generated.resources.call_share_yours_watched
import yapyap.composeapp.generated.resources.call_stream_volume
import yapyap.composeapp.generated.resources.call_unmute_for_me
import yapyap.composeapp.generated.resources.call_user_volume
import yapyap.composeapp.generated.resources.call_video_fullscreen
import yapyap.composeapp.generated.resources.room_unknown_user

private val PICTURE = 64.dp
private val BADGE = 22.dp

/** Under this height a tile without a video is a row, its name beside the picture, if it is [ROW_WIDTH] wide. */
private val ROW_HEIGHT = 100.dp
private val ROW_WIDTH = 150.dp

/** Under this width a tile has icons in place of text on its buttons. */
private val NARROW = 200.dp

/** The people of a call as this user sees and hears them. */
class CallPeople(
    val names: Map<AccountId, String>,
    val localId: AccountId?,
    val mutedForMe: Set<AccountId>,
    /** This user's volume for each account's voice, and for the sound of their screen; missing is 1. */
    val volumes: Map<AccountId, Double>,
    val streamVolumes: Map<AccountId, Double>,
    /** The most both volumes go to. */
    val maxVolume: Double,
    val onToggleMuted: (AccountId) -> Unit,
    val onVolume: (AccountId, Double) -> Unit,
    val onStreamVolume: (AccountId, Double) -> Unit,
)

/** Screen sharing for the call view: sharing ours and watching others' (watching a screen is explicit, §12.4.4). */
class CallScreens(
    /** Opens the share dialog ([ScreenPickerDialog]). */
    val share: () -> Unit,
    val stop: () -> Unit,
    val watch: (AccountId) -> Unit,
    val stopWatching: (AccountId) -> Unit,
)

/** What a tile's click and buttons do; null hides the button. */
class CallTileActions(
    /** Makes its video large, or small again. */
    val onClick: (() -> Unit)?,
    val onWatch: (() -> Unit)?,
    /** Closes the watched screen this tile shows. */
    val onStopWatching: (() -> Unit)?,
    /** Changes between a phone's front and back camera. */
    val onSwitchCamera: (() -> Unit)?,
    /** Shows or hides what our own share sends. */
    val onPreview: (() -> Unit)?,
    val onStopSharing: (() -> Unit)?,
    /** Turns its video by 90 degrees; only the large one has the buttons. */
    val onTurn: ((clockwise: Boolean) -> Unit)?,
    /** Shows its video in a window of its own. */
    val onPopOut: (() -> Unit)?,
    /** Gives its video a whole screen. */
    val onFullscreen: (() -> Unit)?,
)

/**
 * One [tile] of a call at whatever size its parent gives it: a camera or screen, or the person's picture, with the name
 * and the marks on top. A right-click (on touch a long press) on another person offers a mute and volumes for this user
 * only. As the [stage] it shows its video whole, and says that it waits for it; smaller, a video fills the tile. For a
 * pointer the large video's controls and a watched screen's button to close it show while it moves over them, the large
 * screen's as a [StreamBar] that needs [stream].
 */
@Composable
fun CallTileView(
    tile: CallTile,
    people: CallPeople,
    /** The moving picture of [tile], null while there is none (its first frame is on the way). */
    video: Video?,
    show: ShowVideo,
    mirrored: Boolean,
    speaking: Boolean,
    /** How the direct connection to them stands; null where there is none to tell of. */
    connection: PeerConnectionState?,
    actions: CallTileActions,
    modifier: Modifier = Modifier,
    stage: Boolean = false,
    turn: Turn = Turn.None,
    /** The volume and the rest of the screen this tile shows; null for any other tile. */
    stream: StreamActions? = null,
    /** Told the shape (width over height) of the video each time it changes. */
    onShape: (Float) -> Unit = {},
) {
    val colors = yapColors
    val account = tile.participant.account
    val name = people.names[account] ?: stringResource(Res.string.room_unknown_user)
    val ring by animateColorAsState(if (speaking) colors.statusOnline else Color.Transparent)
    val screen = tile.content == CallTileContent.Screen || tile.content is CallTileContent.OwnScreen
    val touch = touchInput()
    val pointer = rememberPointerControls()
    val hasControls = stage || actions.onStopWatching != null
    val controlsShown = hasControls && (touch || pointer.shown)
    PersonMenu(account, tile.participant.streaming, people, modifier) {
        BoxWithConstraints(
            Modifier.fillMaxSize()
                .clip(RoundedCornerShape(YapRadius.md))
                .background(if (screen && video != null) Color.Black else colors.bgRaised)
                .border(3.dp, ring, RoundedCornerShape(YapRadius.md))
                .then(if (hasControls && !touch) pointer.watch() else Modifier)
                .then(
                    // Without the usual highlight, which would dim a video for as long as the pointer is over it.
                    actions.onClick?.let {
                        Modifier.clickable(interactionSource = null, indication = null, role = Role.Button, onClick = it)
                    } ?: Modifier,
                ),
        ) {
            val narrow = maxWidth < NARROW
            val row = !tile.video && maxHeight < ROW_HEIGHT && maxWidth >= ROW_WIDTH
            if (row && !screen) {
                PersonRow(tile, name, people, connection, actions.onWatch)
                return@BoxWithConstraints
            }
            if (video != null) {
                VideoView(video, show, mirrored, Modifier.fillMaxSize(), cropped = !stage, turn = turn, onShape = onShape)
            } else {
                Placeholder(tile, name, connection, stage, minOf(PICTURE, maxHeight * 0.5f))
            }
            if (controlsShown) {
                actions.onStopWatching?.let {
                    PictureButton(
                        FontAwesomeIcons.Solid.Times,
                        stringResource(Res.string.call_share_stop_watching),
                        it,
                        Modifier.align(Alignment.TopEnd).padding(4.dp),
                    )
                }
            }
            if (stage && !touch && stream != null && actions.onTurn != null && actions.onFullscreen != null) {
                StreamBar(
                    stream,
                    StreamBarButtons(actions.onTurn, actions.onPopOut, onToggleFullscreen = actions.onFullscreen),
                    pointer,
                    Modifier.align(Alignment.BottomCenter),
                )
                return@BoxWithConstraints
            }
            if (screen || (tile.participant.streaming && tile.unwatched)) {
                Box(Modifier.align(Alignment.TopStart).padding(6.dp)) { LiveBadge() }
            }
            Column(Modifier.align(Alignment.TopEnd).padding(4.dp), horizontalAlignment = Alignment.End) {
                actions.onSwitchCamera?.let {
                    PictureButton(FontAwesomeIcons.Solid.SyncAlt, stringResource(Res.string.call_camera_switch), it)
                }
                if (!screen) ConnectionBadge(connection)
            }
            Row(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.Bottom,
            ) {
                Box(Modifier.weight(1f)) { TileLabel(tile, name, people) }
                TileButtons(tile, actions, narrow, overVideo = stage && controlsShown)
            }
        }
    }
}

/** What a tile shows while no picture moves in it. */
@Composable
private fun BoxScope.Placeholder(
    tile: CallTile,
    name: String,
    connection: PeerConnectionState?,
    stage: Boolean,
    picture: Dp,
) {
    val colors = yapColors
    when (tile.content) {
        CallTileContent.Person, CallTileContent.Camera -> YapAvatar(
            tile.participant.account,
            name,
            Modifier.align(Alignment.Center).connectionAlpha(connection),
            size = picture,
        )

        CallTileContent.Screen, is CallTileContent.OwnScreen -> if (stage) {
            BasicText(
                stringResource(Res.string.call_share_waiting),
                style = yapType.bodySm.copy(color = colors.textMuted),
                modifier = Modifier.align(Alignment.Center),
            )
        } else {
            Icon(
                FontAwesomeIcons.Solid.Desktop,
                null,
                Modifier.align(Alignment.Center).size(picture / 2),
                colors.iconMuted,
            )
        }
    }
}

/** A low tile: the picture, and beside it the name with its marks. */
@Composable
private fun PersonRow(
    tile: CallTile,
    name: String,
    people: CallPeople,
    connection: PeerConnectionState?,
    onWatch: (() -> Unit)?,
) {
    val colors = yapColors
    Row(
        Modifier.fillMaxSize().padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        YapAvatar(tile.participant.account, name, Modifier.connectionAlpha(connection), size = 32.dp)
        Marks(tile.participant, people)
        BasicText(
            name,
            style = yapType.bodySmMedium.copy(color = colors.textDefault),
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        ConnectionBadge(connection)
        if (tile.unwatched) LiveBadge()
        onWatch?.let {
            YapFilledIconButton(
                FontAwesomeIcons.Solid.Eye,
                stringResource(Res.string.call_share_watch),
                it,
                variant = YapButtonVariant.Primary,
            )
        }
    }
}

/** The name over a tile's lower left corner, with whether they are muted; our own share says who watches it. */
@Composable
private fun TileLabel(tile: CallTile, name: String, people: CallPeople) {
    val content = tile.content
    val text = when (content) {
        CallTileContent.Person, CallTileContent.Camera -> name
        CallTileContent.Screen -> stringResource(Res.string.call_share_of, name)
        is CallTileContent.OwnScreen -> {
            val unknown = stringResource(Res.string.room_unknown_user)
            val watchers = content.watchers.map { people.names[it] ?: unknown }.sorted()
            if (watchers.isEmpty()) {
                stringResource(Res.string.call_share_yours)
            } else {
                stringResource(Res.string.call_share_yours_watched, watchers.joinToString(", "))
            }
        }
    }
    Pill(text, yapColors.scrim) {
        if (content !is CallTileContent.OwnScreen) Marks(tile.participant, people)
    }
}

/** Deafened or muted, and muted for this user only. */
@Composable
private fun Marks(participant: CallParticipant, people: CallPeople) {
    val colors = yapColors
    val size = Modifier.size(12.dp)
    if (participant.deafened) {
        Icon(
            FontAwesomeIcons.Solid.Headphones,
            stringResource(Res.string.call_deafened),
            size.slash(true, colors.danger),
            colors.danger,
        )
    } else if (participant.muted) {
        Icon(FontAwesomeIcons.Solid.MicrophoneSlash, stringResource(Res.string.call_muted), size, colors.danger)
    }
    if (participant.account in people.mutedForMe) {
        Icon(FontAwesomeIcons.Solid.VolumeMute, stringResource(Res.string.call_muted_for_me), size, colors.warning)
    }
}

/** Watching, turning and the whole screen for a large video ([overVideo]), and our own share's preview and stop. */
@Composable
private fun TileButtons(tile: CallTile, actions: CallTileActions, narrow: Boolean, overVideo: Boolean) {
    actions.onWatch?.let {
        val label = stringResource(Res.string.call_share_watch)
        if (narrow) {
            YapFilledIconButton(FontAwesomeIcons.Solid.Eye, label, it, variant = YapButtonVariant.Primary)
        } else {
            YapButton(label, it, compact = true, icon = FontAwesomeIcons.Solid.Eye)
        }
    }
    if (overVideo) {
        actions.onTurn?.let { onTurn -> TurnButtons(onTurn, Modifier.pictureDisc(), 16.dp, Color.White) }
        actions.onFullscreen?.let {
            PictureButton(FontAwesomeIcons.Solid.Expand, stringResource(Res.string.call_video_fullscreen), it)
        }
    }
    val own = tile.content as? CallTileContent.OwnScreen ?: return
    actions.onPreview?.let {
        YapFilledIconButton(
            if (own.previewed) FontAwesomeIcons.Solid.EyeSlash else FontAwesomeIcons.Solid.Eye,
            stringResource(if (own.previewed) Res.string.call_share_hide_preview else Res.string.call_share_preview),
            it,
        )
    }
    // On a phone's small tile the call's own button is close by, and there is room for one here.
    if (!narrow) {
        actions.onStopSharing?.let {
            YapFilledIconButton(
                FontAwesomeIcons.Solid.Stop,
                stringResource(Res.string.call_share_stop),
                it,
                variant = YapButtonVariant.Danger,
            )
        }
    }
}

@Composable
private fun ConnectionBadge(connection: PeerConnectionState?) {
    val colors = yapColors
    when (connection) {
        PeerConnectionState.CONNECTING -> CallBadge(
            FontAwesomeIcons.Solid.Signal,
            stringResource(Res.string.call_peer_connecting),
            colors.warning,
        )

        PeerConnectionState.FAILED -> CallBadge(
            FontAwesomeIcons.Solid.ExclamationTriangle,
            stringResource(Res.string.call_peer_failed),
            colors.danger,
        )

        PeerConnectionState.CONNECTED, null -> Unit
    }
}

private fun Modifier.connectionAlpha(connection: PeerConnectionState?): Modifier =
    alpha(if (connection == PeerConnectionState.CONNECTED || connection == null) 1f else 0.45f)

/** [content] with the menu for another person's sound: a popup at a right-click, a sheet on a long press. */
@Composable
private fun PersonMenu(
    account: AccountId,
    streaming: Boolean,
    people: CallPeople,
    modifier: Modifier,
    content: @Composable () -> Unit,
) {
    val muted = account in people.mutedForMe
    val items = listOf(
        ContextMenuItem(
            if (muted) FontAwesomeIcons.Solid.VolumeUp else FontAwesomeIcons.Solid.VolumeMute,
            stringResource(if (muted) Res.string.call_unmute_for_me else Res.string.call_mute_for_me),
            onClick = { people.onToggleMuted(account) },
        ),
    )
    val volume = stringResource(Res.string.call_user_volume).uppercase()
    val streamVolume = stringResource(Res.string.call_stream_volume).uppercase()
    YapActionMenuArea(
        items = items,
        modifier = modifier,
        header = {
            Column {
                VolumeSlider(volume, people.volumes[account] ?: 1.0, people.maxVolume) { people.onVolume(account, it) }
                if (streaming) {
                    VolumeSlider(streamVolume, people.streamVolumes[account] ?: 1.0, people.maxVolume) {
                        people.onStreamVolume(account, it)
                    }
                }
            }
        },
        enabled = account != people.localId,
    ) { content() }
}

/** A small round status icon on a tile's or button's edge, cut out of the background by a ring of it. */
@Composable
internal fun CallBadge(
    icon: ImageVector,
    description: String,
    tint: Color,
    modifier: Modifier = Modifier,
    size: Dp = BADGE,
    slashed: Boolean = false,
) {
    val colors = yapColors
    Box(
        modifier.size(size).border(2.dp, colors.bgApp, CircleShape).clip(CircleShape).background(colors.bgRaised),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, description, Modifier.size(size / 2).slash(slashed, tint), tint)
    }
}

/** The red LIVE pill of a participant sharing their screen. */
@Composable
internal fun LiveBadge() {
    Pill(
        stringResource(Res.string.call_share_live_badge),
        yapColors.danger,
        corner = YapRadius.xs,
        padding = PaddingValues(horizontal = 6.dp, vertical = 1.dp),
    )
}

/** A line of white [text] on [color], after what [start] draws. */
@Composable
internal fun Pill(
    text: String,
    color: Color,
    modifier: Modifier = Modifier,
    corner: Dp = YapRadius.sm,
    padding: PaddingValues = PaddingValues(horizontal = 8.dp, vertical = 3.dp),
    start: @Composable () -> Unit = {},
) {
    Row(
        modifier.clip(RoundedCornerShape(corner)).background(color).padding(padding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        start()
        BasicText(
            text,
            style = yapType.bodyXsMedium.copy(color = Color.White),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

