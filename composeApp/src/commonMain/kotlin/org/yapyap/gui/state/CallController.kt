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
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString
import org.yapyap.gui.prefs.UiPreferencesController
import org.yapyap.gui.prefs.VoicePrefs
import org.yapyap.gui.session.runGuarded
import org.yapyap.media.AudioOptions
import org.yapyap.media.Media
import org.yapyap.media.MediaDeviceId
import org.yapyap.orchestrator.runtime.call.CallService
import org.yapyap.orchestrator.runtime.call.CurrentCall
import org.yapyap.orchestrator.runtime.call.JoinRefusal
import org.yapyap.orchestrator.runtime.call.JoinResult
import org.yapyap.orchestrator.runtime.call.RoomCall
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.call_failed
import yapyap.composeapp.generated.resources.call_refused_not_member
import yapyap.composeapp.generated.resources.call_refused_room_gone
import kotlin.time.TimeSource

/** Who is speaking in the current call: this device, and the accounts of the peer devices that are. */
data class Speaking(val self: Boolean, val accounts: Set<AccountId>) {
    companion object {
        val NONE = Speaking(false, emptySet())
    }
}

/**
 * The shell's calls: the live calls, the one this device is in and the rooms ringing here, straight from
 * `runtime.calls`, plus the user's call actions. Refusals and failures become toasts; nothing is thrown
 * into composition.
 *
 * The voice settings are saved in [prefs]; [start] hands them to the core now and on every change
 * (docs/av/design.md §12.4.6), and decides who is speaking from the core's levels (§12.4.5).
 */
class CallController(
    private val scope: CoroutineScope,
    private val calls: CallService,
    private val media: Media,
    private val prefs: UiPreferencesController,
    private val clockMillis: () -> Long = TimeSource.Monotonic.markNow()
        .let { start -> { start.elapsedNow().inWholeMilliseconds } },
    private val onError: (String) -> Unit,
) {
    val live: StateFlow<Map<RoomId, RoomCall>> = calls.calls
    val current: StateFlow<CurrentCall?> = calls.current
    val ringing: StateFlow<Set<RoomId>> = calls.ringing

    /** Accounts this user muted for themselves. */
    val mutedUsers: StateFlow<Set<AccountId>> = prefs.prefs
        .map { p -> p.voice.mutedUsers.map(::AccountId).toSet() }
        .stateIn(scope, SharingStarted.Eagerly, prefs.prefs.value.voice.mutedUsers.map(::AccountId).toSet())

    private val pushToTalkMutable = MutableStateFlow(false)

    /** Push-to-talk is on (and has a key): the microphone transmits only while the key is held. */
    val pushToTalk: StateFlow<Boolean> = pushToTalkMutable.asStateFlow()

    // What this device should transmit; one collector applies it, so presses apply in order.
    private val transmit = MutableStateFlow(true)

    private val speakingMutable = MutableStateFlow(Speaking.NONE)
    val speaking: StateFlow<Speaking> = speakingMutable.asStateFlow()

    /** Applies the saved settings and keeps them applied, and keeps [speaking] current; runs until cancelled. */
    suspend fun start() = coroutineScope {
        val voice = prefs.prefs.map { it.voice }.distinctUntilChanged()
        launch {
            voice.map { it.inputDevice?.let(::MediaDeviceId) to it.audioOptions() }.distinctUntilChanged()
                .collect { (device, options) -> guarded { calls.setInput(device, options) } }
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
        launch {
            voice.map { it.pushToTalk && it.pushToTalkKey != null }.distinctUntilChanged().collect { on ->
                pushToTalkMutable.value = on
                transmit.value = !on
            }
        }
        launch { transmit.collect { on -> guarded { calls.setTransmitting(on) } } }
        launch { trackSpeaking() }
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

    /** Starts the room's call, or joins it when it is live; the current call is left first. */
    fun join(roomId: RoomId) = act {
        when (val result = calls.join(roomId)) {
            JoinResult.Joined -> Unit
            is JoinResult.Refused -> onError(
                getString(
                    when (result.reason) {
                        JoinRefusal.NOT_MEMBER -> Res.string.call_refused_not_member
                        JoinRefusal.ROOM_GONE -> Res.string.call_refused_room_gone
                    },
                ),
            )
        }
    }

    fun leave() = act { calls.leave() }

    fun decline(roomId: RoomId) = act { calls.decline(roomId) }

    fun toggleMute() = act { calls.setMuted(!(current.value?.self?.muted ?: false)) }

    fun toggleDeafen() = act { calls.setDeafened(!(current.value?.self?.deafened ?: false)) }

    /** Each level update decides, and once more after the hold, so a ring goes out when the levels stop changing. */
    private suspend fun trackSpeaking() {
        // A null key is this device.
        val detector = SpeakingDetector<PeerId?>()
        combine(calls.audioLevels, calls.current) { levels, call -> levels to call }.collectLatest { (levels, call) ->
            if (call == null) {
                detector.clear()
                speakingMutable.value = Speaking.NONE
                return@collectLatest
            }
            val self = if (call.self.muted || !call.self.transmitting) 0f else levels.self
            val all: Map<PeerId?, Float> = levels.peers + (null to self)
            fun decide() {
                val loud = detector.update(all, clockMillis())
                speakingMutable.value = Speaking(
                    self = null in loud,
                    accounts = call.peers.filter { it.device in loud }.map { it.account }.toSet(),
                )
            }
            decide()
            delay(SPEAKING_HOLD_MILLIS)
            decide()
        }
    }

    private suspend fun guarded(block: suspend () -> Unit) {
        if (runGuarded { block() }.isFailure) onError(getString(Res.string.call_failed))
    }

    private fun act(block: suspend () -> Unit) {
        scope.launch { guarded(block) }
    }
}

private fun VoicePrefs.audioOptions() = AudioOptions(echoCancellation, noiseSuppression, autoGainControl)
