package org.yapyap.gui.state

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString
import org.yapyap.gui.media.Turn
import org.yapyap.gui.media.Video
import org.yapyap.gui.prefs.StreamAudio
import org.yapyap.gui.prefs.StreamQuality
import org.yapyap.gui.prefs.UiPreferencesController
import org.yapyap.gui.session.runGuarded
import org.yapyap.media.AudioApp
import org.yapyap.media.AudioAppId
import org.yapyap.media.DesktopAudio
import org.yapyap.media.Media
import org.yapyap.media.MediaDevice
import org.yapyap.media.MediaDeviceId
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
import yapyap.composeapp.generated.resources.call_failed
import yapyap.composeapp.generated.resources.call_media_stalled
import yapyap.composeapp.generated.resources.call_microphone_lost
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

/** How the user opened a screen's own window, which is also where leaving its fullscreen goes back to. */
enum class StreamWindowStart {
    Window,

    /** Straight from the call; leaving fullscreen returns to the call. */
    Fullscreen,
}

/** How long somebody speaks before a small window turns to their camera. */
private val TALKER_HOLD = 1.5.seconds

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
    askCamera: suspend () -> Boolean = { true },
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

    /** This user's playback volume per account, 0 to `VoicePrefs.maxVolume`; an account missing here plays at 1 (as received). */
    val userVolumes: StateFlow<Map<AccountId, Double>> = prefs.prefs
        .map { p -> p.voice.userVolumes.mapKeys { AccountId(it.key) } }
        .stateIn(
            scope,
            SharingStarted.Eagerly,
            prefs.prefs.value.voice.userVolumes.mapKeys { AccountId(it.key) },
        )

    /** This user's screen share sound volume per account, as [userVolumes]; missing is 1. */
    val streamVolumes: StateFlow<Map<AccountId, Double>> = prefs.prefs
        .map { p -> p.voice.streamVolumes.mapKeys { AccountId(it.key) } }
        .stateIn(
            scope,
            SharingStarted.Eagerly,
            prefs.prefs.value.voice.streamVolumes.mapKeys { AccountId(it.key) },
        )

    private val cameras = CameraOpener(media, askCamera, onError)
    private val cameraMutable = MutableStateFlow<OpenedCamera?>(null)

    /** The camera last turned on in a call; null before the first. */
    val camera: StateFlow<OpenedCamera?> = cameraMutable.asStateFlow()

    private val pushToTalkMutable = MutableStateFlow(false)

    /** Push-to-talk is on (and has a key): the microphone transmits only while the key is held. */
    val pushToTalk: StateFlow<Boolean> = pushToTalkMutable.asStateFlow()

    // What this device should transmit; one collector applies it, so presses apply in order.
    private val transmit = MutableStateFlow(true)

    // The accounts whose cameras show in a call view or the small window; one collector watches exactly those.
    private val shownCameras = MutableStateFlow(emptySet<AccountId>())

    // Whether the app is on screen at all; off it no camera shows.
    private val onScreen = MutableStateFlow(true)

    private val speakingMutable = MutableStateFlow(Speaking.NONE)
    val speaking: StateFlow<Speaking> = speakingMutable.asStateFlow()

    private val talkerMutable = MutableStateFlow<AccountId?>(null)

    /**
     * Whose camera follows the talk: of those with one on, who last spoke for [TALKER_HOLD]. They keep it while they
     * speak and until somebody else does.
     */
    val talker: StateFlow<AccountId?> = talkerMutable.asStateFlow()

    private val focusedMutable = MutableStateFlow<CallVideoKey?>(null)

    /** The video the call view shows as its stage. */
    val focused: StateFlow<CallVideoKey?> = focusedMutable.asStateFlow()

    private val poppedOutMutable = MutableStateFlow<Map<CallVideoKey, StreamWindowStart>>(emptyMap())

    /** The screens shown in their own OS windows, with how each was opened. */
    val poppedOut: StateFlow<Map<CallVideoKey, StreamWindowStart>> = poppedOutMutable.asStateFlow()

    private val turnsMutable = MutableStateFlow<Map<CallVideoKey, Turn>>(emptyMap())

    /** The videos this user turned, wherever they show; one is forgotten when it ends or is no longer watched. */
    val turns: StateFlow<Map<CallVideoKey, Turn>> = turnsMutable.asStateFlow()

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
            voice.map { it.receiveLimit() }.distinctUntilChanged()
                .collect { limit -> guarded { calls.setReceiveLimit(limit) } }
        }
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
        launch {
            voice.map { it.voiceData.limit }.distinctUntilChanged()
                .collect { limit -> guarded { media.setVoiceLimit(limit) } }
        }
        launch {
            voice.map { it.inputGain }.distinctUntilChanged()
                .collect { gain -> guarded { media.setInputGain(gain) } }
        }
        launch { watchShownCameras() }
        launch { trackSpeaking() }
        launch { trackTalker() }
        launch { pruneVideos() }
        launch { tellMicrophoneLost() }
        launch { mediaStalled.collect { stalled -> if (stalled) onError(getString(Res.string.call_media_stalled)) } }
    }

    /** Says so when the call goes on without its microphone; one joined without any says it by the mute button. */
    private suspend fun tellMicrophoneLost() {
        var before: CurrentCall? = null
        calls.current.collect { call ->
            val lost = call != null && !call.self.microphone &&
                    before?.roomId == call.roomId && before?.self?.microphone == true
            before = call
            if (lost) onError(getString(Res.string.call_microphone_lost))
        }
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

    /** Sets how loud [account]'s voice plays for this user, 0 to `VoicePrefs.maxVolume` (1 as received); saved, and handed to the core. */
    fun setUserVolume(account: AccountId, volume: Double) {
        prefs.update { p ->
            p.copy(voice = p.voice.copy(userVolumes = p.voice.userVolumes.withVolume(account.id, volume, p.voice.maxVolume)))
        }
    }

    /** Plays calls on [device] (null: where the system routes them); saved, so the next call starts there too. */
    fun setOutputDevice(device: MediaDeviceId?) {
        // Choosing the same one again is no change of the settings, but the system may have moved the call since.
        if (device?.value == prefs.prefs.value.voice.outputDevice) return act { media.setPlayoutDevice(device) }
        prefs.update { p -> p.copy(voice = p.voice.copy(outputDevice = device?.value)) }
    }

    /** Records calls with [device] (null: the system's choice, on a phone the output's own microphone); saved. */
    fun setInputDevice(device: MediaDeviceId?) {
        prefs.update { p -> p.copy(voice = p.voice.copy(inputDevice = device?.value)) }
    }

    /** Sets how loud [account]'s screen share sound plays for this user, as [setUserVolume]; saved. */
    fun setStreamVolume(account: AccountId, volume: Double) {
        prefs.update { p ->
            p.copy(voice = p.voice.copy(streamVolumes = p.voice.streamVolumes.withVolume(account.id, volume, p.voice.maxVolume)))
        }
    }

    /**
     * Starts the room's call, or joins it when it is live; the current call is left first. The permissions a call needs
     * are asked for first; without the microphone's, the call is joined listening only, and a toast says why.
     * The returned job ends once it joined or was refused.
     */
    fun join(roomId: RoomId): Job = scope.launch {
        guarded {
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
        val voice = prefs.prefs.value.voice
        turnOn { cameras.open(voice.cameraDevice, voice.cameraFormat()) }
    }

    /**
     * Changes a phone's camera that is on for the one looking the other way. The one in use closes first: many phones
     * cannot open both.
     */
    fun switchCamera() = act {
        val call = current.value ?: return@act
        val other = camera.value?.other ?: return@act
        if (SourceKind.CAMERA !in call.self.published) return@act
        calls.unpublish(SourceKind.CAMERA)
        turnOn { cameras.open(other, prefs.prefs.value.voice.cameraFormat()) }
    }

    private suspend fun turnOn(open: suspend () -> OpenedCamera?) {
        val opened = open() ?: return
        cameraMutable.value = opened
        if (calls.publish(SourceKind.CAMERA, opened.source) is Outcome.Refused) media.close(opened.source)
    }

    /**
     * Watches the cameras of exactly [accounts] in the current call, and stops watching the rest: the shell calls it
     * with the cameras it shows (docs/modules/av/design.md §12.4.4).
     */
    fun showCameras(accounts: Set<AccountId>) {
        shownCameras.value = accounts
    }

    /** Whether the app is on screen, in its window or the system's small one; off it no camera is watched. */
    fun setOnScreen(on: Boolean) {
        onScreen.value = on
    }

    /** Brings the call's watched cameras to the shown ones, from the call's own state, one change at a time. */
    private suspend fun watchShownCameras() {
        combine(shownCameras, onScreen, calls.current) { shown, on, call ->
            call?.let { (if (on) shown else emptySet()) to it.self.watching }
        }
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

    /** The saved screen share quality, for the share dialog's first choice. */
    fun savedStreamQuality(): StreamQuality = prefs.prefs.value.voice.streamQuality()

    /** True when this device's GPU encodes video, so the high quality choices cost little CPU. */
    fun hardwareEncoding(): Boolean = media.hardwareVideoCodecs().isNotEmpty()

    /**
     * Shares [device] (from [listScreens]) in the current call, replacing a share already running, at [quality]. Of the
     * quality only the priority is saved: the size and frame rate hold for this share, as the saved ones also say what
     * this device receives. The saved [VoicePrefs.streamAudio][org.yapyap.gui.prefs.VoicePrefs.streamAudio] decides the desktop
     * sound sent with the share: everything but YapYap, [audioApp] alone, or none. Where the platform cannot capture desktop sound (a phone, an older macOS) the
     * share goes out silent; other capture failures keep the screen shared and toast.
     */
    fun shareScreen(device: MediaDeviceId, quality: StreamQuality, audioApp: AudioAppId? = null) = act {
        if (current.value == null) return@act
        prefs.update { p -> p.copy(voice = p.voice.copy(streamPriority = quality.priority)) }
        when (val opened = media.open(device, quality.format(), quality.priority.content)) {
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

    /** "Watch stream": [account]'s screen is sent here until [stopWatchingStream], large when no other video is. */
    fun watchStream(account: AccountId) = act {
        calls.watch(account, SourceKind.SCREEN)
        if (focusedMutable.value == null) focusedMutable.value = CallVideoKey(account, SourceKind.SCREEN)
    }

    fun stopWatchingStream(account: AccountId) {
        dropVideo(CallVideoKey(account, SourceKind.SCREEN))
        act { calls.stopWatching(account, SourceKind.SCREEN) }
    }

    /** Stops watching every screen that has no window of its own: the user closed the small window. */
    fun stopWatchingStreams() {
        val call = current.value ?: return
        call.self.watching.filterValues { SourceKind.SCREEN in it }.keys
            .filter { CallVideoKey(it, SourceKind.SCREEN) !in poppedOut.value }
            .forEach(::stopWatchingStream)
    }

    /** Focuses [key] in the call view, or clears the focus when [key] is already focused. */
    fun toggleFocus(key: CallVideoKey) {
        focusedMutable.value = if (focusedMutable.value == key) null else key
    }

    /** Turns [key] by 90 degrees, for this user only. */
    fun turn(key: CallVideoKey, clockwise: Boolean) {
        turnsMutable.update { it + (key to (it[key] ?: Turn.None).next(clockwise)) }
    }

    /** Shows [key], a screen, in its own OS window, opened as [start] says, and takes it off the stage. */
    fun popOut(key: CallVideoKey, start: StreamWindowStart) {
        require(key.kind == SourceKind.SCREEN) { "Only a screen is popped out: ${key.kind}" }
        poppedOutMutable.value += key to start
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

    /** Keeps [talker]: a new one has to speak for a while first, so the picture does not flicker between people. */
    private suspend fun trackTalker() {
        combine(speaking, calls.current, calls.calls) { speaking, call, rooms ->
            val cameras = rooms[call?.roomId]?.participants.orEmpty().filter { it.camera }.map { it.account }
            val talking = cameras.filter { it in speaking.accounts }
            talking.firstOrNull { it == talker.value } ?: talking.firstOrNull()
        }.distinctUntilChanged().collectLatest { next ->
            if (next == null || next == talker.value) return@collectLatest
            delay(TALKER_HOLD)
            talkerMutable.value = next
        }
    }

    /** Keeps the video state to what the current call still shows: a camera or screen that is still sent and watched. */
    private suspend fun pruneVideos() {
        combine(calls.current, calls.calls) { call, rooms -> call to rooms }.collect { (call, rooms) ->
            val stillShown = { key: CallVideoKey -> call != null && isShown(call, rooms, key) }
            focusedMutable.value = focusedMutable.value?.takeIf(stillShown)
            poppedOutMutable.value = poppedOutMutable.value.filterKeys(stillShown)
            turnsMutable.update { it.filterKeys(stillShown) }
        }
    }

    /** Takes [key] off the stage and out of its own window, wherever it is shown. */
    private fun dropVideo(key: CallVideoKey) {
        if (focusedMutable.value == key) focusedMutable.value = null
        poppedOutMutable.value -= key
        turnsMutable.update { it - key }
    }

    private suspend fun guarded(block: suspend () -> Unit) {
        if (runGuarded { block() }.isFailure) onError(getString(Res.string.call_failed))
    }

    private fun act(block: suspend () -> Unit) {
        scope.launch { guarded(block) }
    }
}

/** A volume clamped to 0 to [max]; exactly 1 (the default) is not stored. */
private fun Map<String, Double>.withVolume(key: String, volume: Double, max: Double): Map<String, Double> {
    val clamped = volume.coerceIn(0.0, max)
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
