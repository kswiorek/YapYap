package org.yapyap.gui.state

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.compose.resources.getString
import org.yapyap.gui.media.Video
import org.yapyap.gui.prefs.StreamAudio
import org.yapyap.gui.prefs.StreamQuality
import org.yapyap.gui.prefs.UiPreferencesController
import org.yapyap.gui.session.runGuarded
import org.yapyap.media.AudioApp
import org.yapyap.media.AudioAppId
import org.yapyap.media.CameraFacing
import org.yapyap.media.DesktopAudio
import org.yapyap.media.Media
import org.yapyap.media.MediaDevice
import org.yapyap.media.MediaDeviceId
import org.yapyap.media.MediaDeviceKind
import org.yapyap.media.OpenResult
import org.yapyap.media.VideoFrame
import org.yapyap.media.VideoSubscription
import org.yapyap.media.VoiceGate
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.call.CallService
import org.yapyap.orchestrator.runtime.call.CurrentCall
import org.yapyap.orchestrator.runtime.call.JoinRefusal
import org.yapyap.orchestrator.runtime.call.RoomCall
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.SourceKind
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.call_camera_failed
import yapyap.composeapp.generated.resources.call_camera_gone
import yapyap.composeapp.generated.resources.call_camera_none
import yapyap.composeapp.generated.resources.call_camera_not_allowed
import yapyap.composeapp.generated.resources.call_failed
import yapyap.composeapp.generated.resources.call_media_stalled
import yapyap.composeapp.generated.resources.call_no_microphone
import yapyap.composeapp.generated.resources.call_refused_not_member
import yapyap.composeapp.generated.resources.call_refused_room_gone
import yapyap.composeapp.generated.resources.call_share_failed
import yapyap.composeapp.generated.resources.call_share_gone
import yapyap.composeapp.generated.resources.call_share_sound_failed
import yapyap.composeapp.generated.resources.refusal_not_ready
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Who is speaking in the current call: this device, and the accounts of the peer devices that are. */
data class Speaking(val self: Boolean, val accounts: Set<AccountId>) {
    companion object {
        val NONE = Speaking(false, emptySet())
    }
}

/** A participant's camera or screen as the call view shows it: what can be focused, shown full or popped out. */
data class CallVideoKey(val account: AccountId, val kind: SourceKind) {
    init {
        require(kind == SourceKind.CAMERA || kind == SourceKind.SCREEN) { "Only a camera or screen is shown: $kind" }
    }
}

/**
 * The shell's calls: the live calls, the one this device is in and the rooms ringing here, straight from
 * `runtime.calls`, plus the user's call actions. Refusals and failures become toasts; nothing is thrown
 * into composition.
 *
 * The voice settings are saved in [prefs]; [start] hands them to the core now and on every change
 * (docs/modules/av/design.md §12.4.6). Who is speaking comes from the core's levels (§12.4.5): peers through one
 * [SpeakingDetector], and this device through the platform's native detector where it has one, or the same
 * detector over the microphone level where it has none.
 */
class CallController(
    private val scope: CoroutineScope,
    private val calls: CallService,
    private val media: Media,
    private val prefs: UiPreferencesController,
    private val clock: () -> Duration = monotonicClock(),
    /** Asks for what a call needs (the platform's `askCallPermissions`); false when the microphone may not be used. */
    private val askPermissions: suspend () -> Boolean = { true },
    /** Asks for the camera (the platform's `askCameraPermission`); false when it may not be used. */
    private val askCamera: suspend () -> Boolean = { true },
    /** The platform has a native voice detector; without one our own ring follows the microphone's level. */
    private val voiceDetector: Boolean = true,
    /** The platform can capture desktop sound; where it cannot, a screen share simply goes out silent. */
    private val desktopAudio: Boolean = true,
    private val onError: (String) -> Unit,
) {
    val live: StateFlow<Map<RoomId, RoomCall>> = calls.calls
    val current: StateFlow<CurrentCall?> = calls.current
    val ringing: StateFlow<Set<RoomId>> = calls.ringing

    /** The platform's audio or video system stopped responding: calls stay stuck until the app restarts. */
    val mediaStalled: StateFlow<Boolean> = media.stalled

    /** Accounts this user muted for themselves. */
    val mutedUsers: StateFlow<Set<AccountId>> = prefs.prefs
        .map { p -> p.voice.mutedUsers.map(::AccountId).toSet() }
        .stateIn(scope, SharingStarted.Eagerly, prefs.prefs.value.voice.mutedUsers.map(::AccountId).toSet())

    /** This user's playback volume per account, 0 to 2; an account missing here plays at 1 (as received). */
    val userVolumes: StateFlow<Map<AccountId, Double>> = prefs.prefs
        .map { p -> p.voice.userVolumes.mapKeys { AccountId(it.key) } }
        .stateIn(
            scope,
            SharingStarted.Eagerly,
            prefs.prefs.value.voice.userVolumes.mapKeys { AccountId(it.key) },
        )

    /** This user's screen share sound volume per account, 0 to 2; missing is 1. */
    val streamVolumes: StateFlow<Map<AccountId, Double>> = prefs.prefs
        .map { p -> p.voice.streamVolumes.mapKeys { AccountId(it.key) } }
        .stateIn(
            scope,
            SharingStarted.Eagerly,
            prefs.prefs.value.voice.streamVolumes.mapKeys { AccountId(it.key) },
        )

    private val cameraFacingMutable = MutableStateFlow<CameraFacing?>(null)

    /** Which way the camera last turned on looks; null for a webcam. */
    val cameraFacing: StateFlow<CameraFacing?> = cameraFacingMutable.asStateFlow()

    private val pushToTalkMutable = MutableStateFlow(false)

    /** Push-to-talk is on (and has a key): the microphone transmits only while the key is held. */
    val pushToTalk: StateFlow<Boolean> = pushToTalkMutable.asStateFlow()

    // What this device should transmit; one collector applies it, so presses apply in order.
    private val transmit = MutableStateFlow(true)

    // The accounts whose cameras the call view shows; one collector watches exactly those.
    private val shownCameras = MutableStateFlow(emptySet<AccountId>())

    private val speakingMutable = MutableStateFlow(Speaking.NONE)
    val speaking: StateFlow<Speaking> = speakingMutable.asStateFlow()

    private val focusedMutable = MutableStateFlow<CallVideoKey?>(null)

    /** The video the call view shows as its stage. */
    val focused: StateFlow<CallVideoKey?> = focusedMutable.asStateFlow()

    private val fullViewMutable = MutableStateFlow<CallVideoKey?>(null)

    /** The video shown over the whole window. */
    val fullView: StateFlow<CallVideoKey?> = fullViewMutable.asStateFlow()

    private val poppedOutMutable = MutableStateFlow<Set<CallVideoKey>>(emptySet())

    /** The screens shown in their own OS windows. */
    val poppedOut: StateFlow<Set<CallVideoKey>> = poppedOutMutable.asStateFlow()

    /**
     * Applies the saved settings and keeps them applied, and keeps [speaking] and the video state current; runs
     * until cancelled.
     */
    suspend fun start() = coroutineScope {
        val voice = prefs.prefs.map { it.voice }.distinctUntilChanged()
        launch {
            voice.map { Triple(it.inputDevice?.let(::MediaDeviceId), it.audioOptions(), it.voiceGate()) }
                .distinctUntilChanged()
                .collect { (device, options, gate) -> guarded { calls.setInput(device, options, gate) } }
        }
        launch {
            voice.map { it.outputDevice?.let(::MediaDeviceId) }.distinctUntilChanged()
                .collect { device -> guarded { media.setPlayoutDevice(device) } }
        }
        launch {
            var applied = emptySet<AccountId>()
            mutedUsers.collect { muted ->
                guarded {
                    (muted - applied).forEach { calls.setUserMuted(it, true) }
                    (applied - muted).forEach { calls.setUserMuted(it, false) }
                }
                applied = muted
            }
        }
        launch { applyVolumes(userVolumes) { account, volume -> calls.setUserVolume(account, volume) } }
        launch { applyVolumes(streamVolumes, calls::setStreamVolume) }
        launch {
            voice.map { it.voiceGate() == VoiceGate.PushToTalk }.distinctUntilChanged().collect { on ->
                pushToTalkMutable.value = on
                transmit.value = !on
            }
        }
        launch { transmit.collect { on -> guarded { calls.setTransmitting(on) } } }
        launch {
            voice.map { it.videoSettings() }.distinctUntilChanged()
                .collect { settings -> guarded { media.setVideoSettings(settings) } }
        }
        launch { watchShownCameras() }
        launch { trackSpeaking() }
        launch { pruneVideos() }
        launch { mediaStalled.collect { stalled -> if (stalled) onError(getString(Res.string.call_media_stalled)) } }
    }

    /** The push-to-talk key went down or up; ignored unless push-to-talk is on. */
    fun setPushToTalkHeld(held: Boolean) {
        if (pushToTalkMutable.value) transmit.value = held
    }

    /** Mutes or unmutes [account] for this user, on every device of theirs; saved, so it lasts. */
    fun toggleUserMuted(account: AccountId) {
        prefs.update { p ->
            val muted = p.voice.mutedUsers
            val next = if (account.id in muted) muted - account.id else muted + account.id
            p.copy(voice = p.voice.copy(mutedUsers = next))
        }
    }

    /** Hands the core every volume that changed in [volumes], 1 for one no longer saved; runs until cancelled. */
    private suspend fun applyVolumes(
        volumes: StateFlow<Map<AccountId, Double>>,
        apply: suspend (AccountId, Double) -> Unit,
    ) {
        var applied = emptyMap<AccountId, Double>()
        volumes.collect { current ->
            guarded {
                (current.keys + applied.keys).forEach { account ->
                    val volume = current[account] ?: 1.0
                    if (volume != (applied[account] ?: 1.0)) apply(account, volume)
                }
            }
            applied = current
        }
    }

    /** Sets how loud [account]'s voice plays for this user, 0 to 2 (1 as received); saved, and handed to the core. */
    fun setUserVolume(account: AccountId, volume: Double) {
        prefs.update { p ->
            p.copy(voice = p.voice.copy(userVolumes = p.voice.userVolumes.withVolume(account.id, volume)))
        }
    }

    /** Plays calls on [device] (null: where the system routes them); saved, so the next call starts there too. */
    fun setOutputDevice(device: MediaDeviceId?) {
        prefs.update { p -> p.copy(voice = p.voice.copy(outputDevice = device?.value)) }
    }

    /** Records calls with [device] (null: the system's choice, on a phone the output's own microphone); saved. */
    fun setInputDevice(device: MediaDeviceId?) {
        prefs.update { p -> p.copy(voice = p.voice.copy(inputDevice = device?.value)) }
    }

    /** Sets how loud [account]'s screen share sound plays for this user, 0 to 2 (1 as received); saved. */
    fun setStreamVolume(account: AccountId, volume: Double) {
        prefs.update { p ->
            p.copy(voice = p.voice.copy(streamVolumes = p.voice.streamVolumes.withVolume(account.id, volume)))
        }
    }

    /**
     * Starts the room's call, or joins it when it is live; the current call is left first. The permissions a call needs
     * are asked for first; without the microphone's, the call is joined listening only, and a toast says why.
     */
    fun join(roomId: RoomId) = act {
        if (!askPermissions()) onError(getString(Res.string.call_no_microphone))
        when (val result = calls.join(roomId)) {
            Outcome.Published -> Unit
            is Outcome.Refused -> onError(
                getString(
                    when (result.reason) {
                        JoinRefusal.NOT_MEMBER -> Res.string.call_refused_not_member
                        JoinRefusal.ROOM_GONE -> Res.string.call_refused_room_gone
                        JoinRefusal.NOT_READY -> Res.string.refusal_not_ready
                    },
                ),
            )
        }
    }

    fun leave() = act { calls.leave() }

    fun decline(roomId: RoomId) = act { calls.decline(roomId) }

    fun toggleMute() = act { calls.setMuted(!(current.value?.self?.muted ?: false)) }

    fun toggleDeafen() = act { calls.setDeafened(!(current.value?.self?.deafened ?: false)) }

    /**
     * Turns the camera on (the saved one, or the first connected) and hands it to the call, or turns it off.
     * A camera the call refuses (we left meanwhile) is closed again here, since it stays ours.
     */
    fun toggleCamera() = act {
        val call = current.value ?: return@act
        if (SourceKind.CAMERA in call.self.published) {
            calls.unpublish(SourceKind.CAMERA)
            return@act
        }
        if (!askCamera()) return@act onError(getString(Res.string.call_camera_not_allowed))
        val device = chosenCamera(prefs.prefs.value.voice.cameraDevice)
            ?: return@act onError(getString(Res.string.call_camera_none))
        turnOn(device)
    }

    /**
     * Changes a phone's camera that is on for the first one looking the other way. The one in use closes first: many
     * phones cannot open both.
     */
    fun switchCamera() = act {
        val call = current.value ?: return@act
        val facing = cameraFacing.value ?: return@act
        if (SourceKind.CAMERA !in call.self.published) return@act
        val other = media.devices.value.firstOrNull {
            it.kind == MediaDeviceKind.CAMERA && it.facing != null && it.facing != facing
        } ?: return@act
        calls.unpublish(SourceKind.CAMERA)
        turnOn(other)
    }

    private suspend fun turnOn(camera: MediaDevice) {
        when (val opened = media.open(camera.id, prefs.prefs.value.voice.cameraQuality.format)) {
            is OpenResult.Opened -> {
                cameraFacingMutable.value = camera.facing
                if (calls.publish(SourceKind.CAMERA, opened.source) is Outcome.Refused) media.close(opened.source)
            }

            OpenResult.DeviceGone -> onError(getString(Res.string.call_camera_gone))
            OpenResult.Failed -> onError(getString(Res.string.call_camera_failed))
            OpenResult.Cancelled -> Unit
        }
    }

    /** The saved camera while connected, else the first one; null without any. Lists devices for a moment if needed. */
    private suspend fun chosenCamera(saved: String?): MediaDevice? {
        val devices = media.devices.value.ifEmpty {
            withTimeoutOrNull(DEVICE_LISTING) { media.devices.first { it.isNotEmpty() } }.orEmpty()
        }
        val cameras = devices.filter { it.kind == MediaDeviceKind.CAMERA }
        return cameras.firstOrNull { it.id.value == saved } ?: cameras.firstOrNull()
    }

    /**
     * Watches the cameras of exactly [accounts] in the current call, and stops watching the rest: the call view
     * calls it with the cameras it shows, and with none when it goes away (docs/modules/av/design.md §12.4.4).
     */
    fun showCameras(accounts: Set<AccountId>) {
        shownCameras.value = accounts
    }

    /** Brings the call's watched cameras to the shown ones, from the call's own state, one change at a time. */
    private suspend fun watchShownCameras() {
        combine(shownCameras, calls.current) { shown, call -> call?.let { shown to it.self.watching } }
            .distinctUntilChanged()
            .collect { pair ->
                val (shown, watching) = pair ?: return@collect
                val watched = watching.filterValues { SourceKind.CAMERA in it }.keys
                guarded {
                    (shown - watched).forEach { calls.watch(it, SourceKind.CAMERA) }
                    (watched - shown).forEach { calls.stopWatching(it, SourceKind.CAMERA) }
                }
            }
    }

    /** The screens and windows that can be shared now, for the picker. */
    suspend fun listScreens(): List<MediaDevice> = media.listScreens()

    /** The apps playing sound now, for the share dialog's choice of one app (see [StreamAudio.ONE_APP]). */
    suspend fun listAudioApps(): List<AudioApp> = media.listAudioApps()

    /** True when the saved stream sound is one app and this platform can capture desktop sound, so the share
     * dialog asks which app to send. */
    fun shareOneApp(): Boolean = desktopAudio && prefs.prefs.value.voice.streamAudio == StreamAudio.ONE_APP

    /** The screen share quality saved as the default, for the share dialog's first choice. */
    fun savedStreamQuality(): StreamQuality = prefs.prefs.value.voice.streamQuality()

    /** True when this device's GPU encodes video, so the high quality choices cost little CPU. */
    fun hardwareEncoding(): Boolean = media.hardwareVideoCodecs().isNotEmpty()

    /**
     * Shares [device] (from [listScreens]) in the current call, replacing a share already running, at [quality] (the
     * saved default when null). A quality given is saved as the new default. Then the saved
     * [VoicePrefs.streamAudio][org.yapyap.gui.prefs.VoicePrefs.streamAudio] decides the desktop sound sent with it:
     * everything but YapYap, [audioApp] alone, or none. Where the platform cannot capture desktop sound (macOS) the
     * share goes out silent; other capture failures keep the screen shared and toast.
     */
    fun shareScreen(device: MediaDeviceId, audioApp: AudioAppId? = null, quality: StreamQuality? = null) = act {
        if (current.value == null) return@act
        if (quality != null) {
            prefs.update { p ->
                p.copy(
                    voice = p.voice.copy(streamResolution = quality.resolution, streamFrameRate = quality.frameRate),
                )
            }
        }
        val format = quality?.format() ?: prefs.prefs.value.voice.streamQuality().format()
        when (val opened = media.open(device, format)) {
            is OpenResult.Opened -> if (calls.publish(SourceKind.SCREEN, opened.source) is Outcome.Refused) {
                media.close(opened.source)
            } else {
                shareDesktopSound(audioApp)
            }

            OpenResult.DeviceGone -> onError(getString(Res.string.call_share_gone))
            OpenResult.Failed -> onError(getString(Res.string.call_share_failed))
            // The system's picker was dismissed: nothing to share, nothing to say.
            OpenResult.Cancelled -> Unit
        }
    }

    /** Publishes the desktop sound for the screen just shared, as the saved choice says; nothing for [StreamAudio.OFF]. */
    private suspend fun shareDesktopSound(audioApp: AudioAppId?) {
        if (!desktopAudio) return
        val target = when (prefs.prefs.value.voice.streamAudio) {
            StreamAudio.OFF -> return
            StreamAudio.ALL_EXCEPT_YAPYAP -> DesktopAudio.AllButOurs
            StreamAudio.ONE_APP -> DesktopAudio.App(audioApp ?: return)
        }
        when (val opened = media.openDesktopAudio(target)) {
            is OpenResult.Opened -> if (calls.publish(
                    SourceKind.SCREEN_AUDIO,
                    opened.source
                ) is Outcome.Refused
            ) {
                media.close(opened.source)
            }

            OpenResult.DeviceGone, OpenResult.Failed -> onError(getString(Res.string.call_share_sound_failed))
            OpenResult.Cancelled -> Unit
        }
    }

    fun stopSharing() = act { calls.unpublish(SourceKind.SCREEN) }

    /** "Watch stream": [account]'s screen is sent here and shown until [stopWatchingStream]. */
    fun watchStream(account: AccountId) = act { calls.watch(account, SourceKind.SCREEN) }

    fun stopWatchingStream(account: AccountId) {
        dropVideo(CallVideoKey(account, SourceKind.SCREEN))
        act { calls.stopWatching(account, SourceKind.SCREEN) }
    }

    /** Focuses [key] in the call view, or clears the focus when [key] is already focused. */
    fun toggleFocus(key: CallVideoKey) {
        focusedMutable.value = if (focusedMutable.value == key) null else key
    }

    /** Shows [key] over the whole window. */
    fun showFull(key: CallVideoKey) {
        fullViewMutable.value = key
    }

    /** Stops showing the video over the whole window. */
    fun closeFull() {
        fullViewMutable.value = null
    }

    /** Shows [key], a screen, in its own OS window, and takes it off the stage and the whole window. */
    fun popOut(key: CallVideoKey) {
        require(key.kind == SourceKind.SCREEN) { "Only a screen is popped out: ${key.kind}" }
        poppedOutMutable.value += key
        if (fullViewMutable.value == key) fullViewMutable.value = null
        if (focusedMutable.value == key) focusedMutable.value = null
    }

    /** Takes [key] back from its own OS window into the call view, focused. */
    fun bringBack(key: CallVideoKey) {
        poppedOutMutable.value -= key
        focusedMutable.value = key
    }

    /** Sends a camera or screen's frames, ours (a self-view) or received, to a renderer: `Media.showVideo`. */
    fun showVideo(video: Video, frames: (VideoFrame) -> Unit): VideoSubscription? = video.subscribe(media, frames)

    /**
     * Each level update decides, and once more after the hold, so a ring goes out when the levels stop changing. With
     * a native voice detector our own ring follows the core's microphone/speaking state; without one (Android) it
     * runs [SpeakingDetector] over `levels.self`, gated by unmuted-and-transmitting. Other participants always go
     * through [SpeakingDetector].
     */
    private suspend fun trackSpeaking() {
        val detector = SpeakingDetector<PeerId>()
        val selfDetector = SpeakingDetector<Boolean>()
        combine(calls.audioLevels, calls.current) { levels, call -> levels to call }.collectLatest { (levels, call) ->
            if (call == null) {
                detector.clear()
                selfDetector.clear()
                speakingMutable.value = Speaking.NONE
                return@collectLatest
            }
            val selfTransmitting = !call.self.muted && call.self.transmitting
            fun decide() {
                val now = clock()
                val loud = detector.update(levels.peers, now)
                val selfLoud = when {
                    voiceDetector -> levels.selfSpeaking
                    !selfTransmitting -> {
                        selfDetector.clear()
                        false
                    }

                    else -> selfDetector.update(mapOf(true to levels.self), now).isNotEmpty()
                }
                speakingMutable.value = Speaking(
                    self = selfTransmitting && selfLoud,
                    accounts = call.peers.filter { it.device in loud }.map { it.account }.toSet(),
                )
            }
            decide()
            delay(SPEAKING_HOLD)
            decide()
        }
    }

    /** Keeps the video state to what the current call still shows: a camera or screen that is still sent and watched. */
    private suspend fun pruneVideos() {
        combine(calls.current, calls.calls) { call, rooms -> call to rooms }.collect { (call, rooms) ->
            val stillShown = { key: CallVideoKey -> call != null && isShown(call, rooms, key) }
            focusedMutable.value = focusedMutable.value?.takeIf(stillShown)
            fullViewMutable.value = fullViewMutable.value?.takeIf(stillShown)
            poppedOutMutable.value = poppedOutMutable.value.filter(stillShown).toSet()
        }
    }

    /** Takes [key] off the stage, the whole window and its own window, wherever it is shown. */
    private fun dropVideo(key: CallVideoKey) {
        if (focusedMutable.value == key) focusedMutable.value = null
        if (fullViewMutable.value == key) fullViewMutable.value = null
        poppedOutMutable.value -= key
    }

    private suspend fun guarded(block: suspend () -> Unit) {
        if (runGuarded { block() }.isFailure) onError(getString(Res.string.call_failed))
    }

    private fun act(block: suspend () -> Unit) {
        scope.launch { guarded(block) }
    }
}

/** A volume clamped to 0 to 2; exactly 1 (the default) is not stored. */
private fun Map<String, Double>.withVolume(key: String, volume: Double): Map<String, Double> {
    val clamped = volume.coerceIn(0.0, 2.0)
    return if (clamped == 1.0) this - key else this + (key to clamped)
}

/** True while [key] is still sent in [call]; a screen also only while this device watches it. */
private fun isShown(call: CurrentCall, rooms: Map<RoomId, RoomCall>, key: CallVideoKey): Boolean {
    val participant = rooms[call.roomId]?.participants?.firstOrNull { it.account == key.account } ?: return false
    return when (key.kind) {
        SourceKind.CAMERA -> participant.camera
        SourceKind.SCREEN ->
            participant.streaming && SourceKind.SCREEN in call.self.watching[key.account].orEmpty()

        SourceKind.MIC, SourceKind.SCREEN_AUDIO -> false
    }
}

/** How long [CallController.toggleCamera] waits for a first device listing. */
private val DEVICE_LISTING = 2.seconds
