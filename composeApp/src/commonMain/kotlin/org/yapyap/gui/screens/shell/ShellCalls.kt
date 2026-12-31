package org.yapyap.gui.screens.shell

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Dp
import androidx.lifecycle.compose.LifecycleStartEffect
import kotlinx.coroutines.flow.StateFlow
import org.yapyap.gui.capabilities.LocalCapabilities
import org.yapyap.gui.media.Video
import org.yapyap.gui.platform.LocalPushToTalkHook
import org.yapyap.gui.prefs.VoicePrefs
import org.yapyap.gui.state.CallController
import org.yapyap.gui.state.CallTile
import org.yapyap.gui.state.CallTileContent
import org.yapyap.gui.state.CallVideoKey
import org.yapyap.gui.state.Speaking
import org.yapyap.gui.state.StreamWindowStart
import org.yapyap.gui.state.shownCameras
import org.yapyap.media.MediaDevice
import org.yapyap.orchestrator.runtime.call.CallParticipant
import org.yapyap.orchestrator.runtime.call.CurrentCall
import org.yapyap.orchestrator.runtime.call.RingOut
import org.yapyap.orchestrator.runtime.call.RoomCall
import org.yapyap.orchestrator.runtime.call.SelfCallState
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.SourceKind

/** The calls as every part of the shell shows them ([CallPane], [RoomCallBar], [SmallCall], [PoppedOutStreams]). */
internal class ShellCalls(
    val controller: CallController,
    val live: Map<RoomId, RoomCall>,
    /** The call this device is in. */
    val current: CurrentCall?,
    val speaking: Speaking,
    /** The audio or video system stopped responding. */
    val stalled: Boolean,
    /** The video shown large. */
    val focused: CallVideoKey?,
    /** Screens shown in windows of their own, with how each was opened. */
    val poppedOut: Map<CallVideoKey, StreamWindowStart>,
    /** False without cameras (no `video` capability). */
    val cameras: Boolean,
    val people: CallPeople,
    val videos: CallVideos,
    /** Null without screen sharing (no `screenShare` capability). */
    val screens: CallScreens?,
    /** A phone's output control ([AudioOutputControl]); null on the desktop. */
    val outputControl: (@Composable (Dp) -> Unit)?,
) {
    fun participants(roomId: RoomId): List<CallParticipant> = live[roomId]?.participants.orEmpty()

    /** Our state in [roomId]'s call; null where this device is not in it. */
    fun self(roomId: RoomId): SelfCallState? = currentIn(roomId)?.self

    /** How calling the others goes, in a call we started in [roomId]; null once somebody answered. */
    fun ringOut(roomId: RoomId): RingOut? = currentIn(roomId)?.ringOut

    /** Our account is in [roomId]'s call, on another device than this one. */
    fun onOtherDevice(roomId: RoomId): Boolean =
        self(roomId) == null && participants(roomId).any { it.account == people.localId }

    /** What moves in [tile]; null while nothing does. */
    fun videoOf(tile: CallTile): Video? = when {
        !tile.video -> null
        tile.content is CallTileContent.OwnScreen -> current?.self?.published?.get(SourceKind.SCREEN)?.let(Video::Local)
        else -> tile.videoKey?.let { videoFor(it, current, people.localId) }
    }

    fun mirrored(tile: CallTile): Boolean =
        tile.participant.account == people.localId && tile.content == CallTileContent.Camera && videos.selfMirrored

    private fun currentIn(roomId: RoomId): CurrentCall? = current?.takeIf { it.roomId == roomId }
}

/** Reads the calls of [controller], and tells it whether the app is on screen. */
@Composable
internal fun rememberShellCalls(
    controller: CallController,
    devices: StateFlow<List<MediaDevice>>,
    voice: VoicePrefs,
    names: Map<AccountId, String>,
    localId: AccountId?,
    screens: CallScreens,
): ShellCalls {
    val capabilities = LocalCapabilities.current
    // Nobody sees a camera while the app is off screen. The app's lifecycle says it: nothing is composed there.
    LifecycleStartEffect(controller) {
        controller.setOnScreen(true)
        onStopOrDispose { controller.setOnScreen(false) }
    }
    val live by controller.live.collectAsState()
    val current by controller.current.collectAsState()
    val speaking by controller.speaking.collectAsState()
    val stalled by controller.mediaStalled.collectAsState()
    val focused by controller.focused.collectAsState()
    val poppedOut by controller.poppedOut.collectAsState()
    val mutedForMe by controller.mutedUsers.collectAsState()
    val userVolumes by controller.userVolumes.collectAsState()
    val streamVolumes by controller.streamVolumes.collectAsState()
    val camera by controller.camera.collectAsState()
    val turns by controller.turns.collectAsState()
    val videos = remember(controller, camera, turns) {
        CallVideos(
            controller::showVideo,
            selfMirrored = camera?.mirrored ?: true,
            onSwitchCamera = if (camera?.other != null) controller::switchCamera else null,
            turns = turns,
            onTurn = controller::turn,
        )
    }
    // It lists the outputs only while a call shows it.
    val outputControl: (@Composable (Dp) -> Unit)? = if (capabilities.callOutputRoutes) {
        { size ->
            val connected by devices.collectAsState()
            AudioOutputControl(
                connected,
                selected = voice.outputDevice,
                onSelect = controller::setOutputDevice,
                microphone = voice.inputDevice,
                onMicrophone = controller::setInputDevice,
                size = size,
            )
        }
    } else {
        null
    }
    return ShellCalls(
        controller = controller,
        live = live,
        current = current,
        speaking = speaking,
        stalled = stalled,
        focused = focused,
        poppedOut = poppedOut,
        cameras = capabilities.video,
        people = CallPeople(
            names = names,
            localId = localId,
            mutedForMe = mutedForMe,
            volumes = userVolumes,
            streamVolumes = streamVolumes,
            maxVolume = voice.maxVolume,
            onToggleMuted = controller::toggleUserMuted,
            onVolume = controller::setUserVolume,
            onStreamVolume = controller::setStreamVolume,
        ),
        videos = videos,
        screens = screens.takeIf { capabilities.screenShare },
        outputControl = outputControl,
    )
}

/**
 * Hears push-to-talk's [key] anywhere on the desktop through the platform's hook, only while [inCall] with push-to-talk on
 * (the hook sees the keyboard outside this window). True once the hook has heard it; until then, and without a hook, the
 * shell hears the key in this window only, where one released elsewhere never comes back up.
 */
@Composable
internal fun pushToTalkHooked(controller: CallController, key: Long?, inCall: Boolean): Boolean {
    val hook = LocalPushToTalkHook.current
    val on by controller.pushToTalk.collectAsState()
    var heard by remember { mutableStateOf(false) }
    LaunchedEffect(hook, on, key, inCall) {
        heard = false
        if (hook == null || !on || key == null || !inCall) return@LaunchedEffect
        try {
            hook.presses(key).collect { held ->
                heard = true
                controller.setPushToTalkHeld(held)
            }
        } finally {
            heard = false
        }
    }
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(windowFocused, heard) { if (!windowFocused && !heard) controller.setPushToTalkHeld(false) }
    return heard
}

/**
 * Cameras are watched while a call view or the small window shows them (docs/modules/av/design.md §12.4.4): those of
 * [viewed], the room whose call view shows our call, else [small]'s. Moving that view between a pane and the whole window
 * does not stop them.
 */
@Composable
internal fun WatchShownCameras(calls: ShellCalls, viewed: RoomId?, small: SmallCall) {
    val localId = calls.people.localId
    val cameras = when {
        !calls.cameras -> emptySet()
        viewed != null -> shownCameras(calls.live[viewed]?.participants.orEmpty(), localId)
        else -> setOfNotNull(small.video?.takeIf { it.kind == SourceKind.CAMERA }?.account) - setOfNotNull(localId)
    }
    LaunchedEffect(cameras) { calls.controller.showCameras(cameras) }
}
