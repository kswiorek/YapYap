package org.yapyap.gui.state

import kotlinx.coroutines.flow.MutableStateFlow
import org.yapyap.media.AudioOptions
import org.yapyap.media.MediaDeviceId
import org.yapyap.media.StreamLimit
import org.yapyap.media.VoiceGate
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.call.AudioLevels
import org.yapyap.orchestrator.runtime.call.CallService
import org.yapyap.orchestrator.runtime.call.CurrentCall
import org.yapyap.orchestrator.runtime.call.JoinRefusal
import org.yapyap.orchestrator.runtime.call.PublishRefusal
import org.yapyap.orchestrator.runtime.call.RoomCall
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.LocalSourceId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.SourceKind

/** A [CallService] over settable state flows that records what it is asked to do, and publishes whatever it is given. */
class RecordingCallService : CallService {
    override val calls = MutableStateFlow<Map<RoomId, RoomCall>>(emptyMap())
    override val current = MutableStateFlow<CurrentCall?>(null)
    override val audioLevels = MutableStateFlow(AudioLevels.NONE)
    override val ringing = MutableStateFlow<Set<RoomId>>(emptySet())

    val inputs = mutableListOf<Pair<MediaDeviceId?, AudioOptions>>()
    val gates = mutableListOf<VoiceGate>()
    val transmitting = mutableListOf<Boolean>()
    val userMuted = mutableListOf<Pair<AccountId, Boolean>>()
    val userVolume = mutableListOf<Triple<AccountId, PeerId?, Double>>()
    val streamVolume = mutableListOf<Pair<AccountId, Double>>()

    val joins = mutableListOf<RoomId>()

    override suspend fun join(roomId: RoomId): Outcome<JoinRefusal> {
        joins += roomId
        return Outcome.Published
    }

    override suspend fun leave() = error("not used by CallController")
    override suspend fun decline(roomId: RoomId) = error("not used by CallController")
    override suspend fun setMuted(muted: Boolean) = error("not used by CallController")
    override suspend fun setDeafened(deafened: Boolean) = error("not used by CallController")

    /** Every publish (kind to source) and unpublish (kind to null), in order. */
    val publishes = mutableListOf<Pair<SourceKind, LocalSourceId?>>()

    /** Every watch change as (account, kind, on), in order. */
    val watches = mutableListOf<Triple<AccountId, SourceKind, Boolean>>()

    override suspend fun publish(kind: SourceKind, source: LocalSourceId): Outcome<PublishRefusal> {
        publishes += kind to source
        return Outcome.Published
    }

    override suspend fun unpublish(kind: SourceKind) {
        publishes += kind to null
    }

    override suspend fun watch(account: AccountId, kind: SourceKind) {
        watches += Triple(account, kind, true)
    }

    override suspend fun stopWatching(account: AccountId, kind: SourceKind) {
        watches += Triple(account, kind, false)
    }

    override suspend fun setTransmitting(on: Boolean) {
        transmitting += on
    }

    override suspend fun setUserMuted(account: AccountId, muted: Boolean, device: PeerId?) {
        userMuted += account to muted
    }

    override suspend fun setInput(device: MediaDeviceId?, audio: AudioOptions, gate: VoiceGate) {
        inputs += device to audio
        gates += gate
    }

    override suspend fun setUserVolume(account: AccountId, volume: Double, device: PeerId?) {
        userVolume += Triple(account, device, volume)
    }

    override suspend fun setStreamVolume(account: AccountId, volume: Double) {
        streamVolume += account to volume
    }

    /** Every stream limit handed to the core, in order. */
    val streamLimits = mutableListOf<Pair<AccountId, StreamLimit?>>()

    override suspend fun setStreamLimit(account: AccountId, limit: StreamLimit?) {
        streamLimits += account to limit
    }
}
