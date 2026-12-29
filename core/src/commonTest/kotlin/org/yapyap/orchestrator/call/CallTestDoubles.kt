package org.yapyap.orchestrator.call

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import org.yapyap.media.AudioOptions
import org.yapyap.media.CallMedia
import org.yapyap.media.MediaDeviceId
import org.yapyap.media.VoiceGate
import org.yapyap.orchestrator.runtime.call.CallLog
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.LocalSourceId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RemoteStreamId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.CallChange
import org.yapyap.protocol.envelopes.SourceKind
import org.yapyap.protocol.envelopes.SystemPayload
import org.yapyap.protocol.envelopes.VideoLimit
import org.yapyap.routing.router.CallAudioLevels
import org.yapyap.routing.router.CallCarrier
import org.yapyap.routing.router.CallHandle
import org.yapyap.routing.router.CallInbound
import org.yapyap.routing.router.PeerConnectionState
import kotlin.time.Duration
import kotlin.uuid.Uuid

/** One `sendPresence` call as the carrier received it. */
internal data class SentPresence(
    val targets: Set<AccountId>,
    val presence: SystemPayload.CallPresence,
    val ringingFor: Duration? = null,
)

/** Call carrier that records every send and lets a test push inbound presence into the service. */
internal class RecordingCallCarrier : CallCarrier {
    private val events = MutableSharedFlow<CallInbound>(extraBufferCapacity = 64)
    override val inbound: Flow<CallInbound> = events

    val sends = mutableListOf<SentPresence>()

    /** When set, [sendPresence] waits on it after recording the send: a held-open fanout for a test. */
    var sendGate: CompletableDeferred<Unit>? = null

    /** Every [setOutgoingMedia] call, in order. */
    val routes = mutableListOf<Map<LocalSourceId, Set<CallHandle>>>()

    /** The routes the latest [setOutgoingMedia] call set; empty before any call. */
    val lastRoutes: Map<LocalSourceId, Set<CallHandle>>
        get() = routes.lastOrNull().orEmpty()

    override val inboundStreams = MutableStateFlow<Map<CallHandle, Map<RemoteStreamId, SourceKind>>>(emptyMap())

    override val connections = MutableStateFlow<Map<CallHandle, PeerConnectionState>>(emptyMap())

    override val audioLevels = MutableStateFlow(CallAudioLevels.NONE)

    /** Our microphone's level as the test sets it; see [inputLevel]. */
    val micLevels = MutableSharedFlow<Double>()

    override fun inputLevel(): Flow<Double> = micLevels

    suspend fun emit(event: CallInbound) {
        events.emit(event)
    }

    override suspend fun sendPresence(
        targets: Collection<AccountId>,
        presence: SystemPayload.CallPresence,
        ringingFor: Duration?,
    ) {
        sends += SentPresence(targets.toSet(), presence, ringingFor)
        sendGate?.await()
    }

    override fun setOutgoingMedia(routes: Map<LocalSourceId, Set<CallHandle>>) {
        this.routes += routes
    }
}

/**
 * Call-side media that records what the call service asks for. [noMic] makes [openMic] come back without a
 * microphone, as a device with none does. [enabledBySource] holds the last enable state per source.
 */
internal class RecordingCallMedia : CallMedia {
    var noMic: Boolean = false

    /** Runs before a microphone opens; one that suspends is slow to open. */
    var beforeMic: suspend () -> Unit = {}

    /** Every [openMic] call, with the options it got; a call that found no microphone is still recorded. */
    val micOptions = mutableListOf<AudioOptions>()

    /** The sources [openMic] returned, in order. */
    val openedMics = mutableListOf<LocalSourceId>()

    val enabledBySource = mutableMapOf<LocalSourceId, Boolean>()
    val closedSources = mutableListOf<LocalSourceId>()

    /** The last enable state per received stream. */
    val enabledByStream = mutableMapOf<RemoteStreamId, Boolean>()

    /** The last volume per received audio stream. */
    val volumeByStream = mutableMapOf<RemoteStreamId, Double>()

    override suspend fun openMic(options: AudioOptions): LocalSourceId? {
        micOptions += options
        beforeMic()
        if (noMic) return null
        return LocalSourceId(Uuid.random()).also {
            openedMics += it
            enabledBySource[it] = true
        }
    }

    override fun setSourceEnabled(source: LocalSourceId, enabled: Boolean) {
        enabledBySource[source] = enabled
    }

    /** Sources a test opened as the GUI would through `Media.open` (a camera, a screen); closing removes them. */
    val openSources = mutableSetOf<LocalSourceId>()

    override fun isOpen(source: LocalSourceId): Boolean = source in openSources || source in openedMics

    override fun closeSource(source: LocalSourceId) {
        closedSources += source
        openSources -= source
    }

    /** What [limited] answers for each limit; one missing here is still opening. No limit is the source itself. */
    val limitedIds = mutableMapOf<VideoLimit, LocalSourceId>()

    /** A test emits when a limit's source is there, having put it in [limitedIds]. */
    override val limitedOpened = MutableSharedFlow<Unit>()

    /** Sources that are sound, which no limit takes anything from. */
    val soundSources = mutableSetOf<LocalSourceId>()

    /** What [limited] was last asked for, by source. */
    val limitsAsked = mutableMapOf<LocalSourceId, Set<VideoLimit>>()

    override fun limited(source: LocalSourceId, limits: Set<VideoLimit>): Map<VideoLimit, LocalSourceId> {
        limitsAsked[source] = limits
        if (source in soundSources) return limits.associateWith { source }
        return (limitedIds + (VideoLimit.NONE to source)).filterKeys { it in limits }
    }

    /** A test emits the source the system ended. */
    override val endedSources = MutableSharedFlow<LocalSourceId>()

    override fun setStreamEnabled(stream: RemoteStreamId, enabled: Boolean) {
        enabledByStream[stream] = enabled
    }

    override fun setStreamVolume(stream: RemoteStreamId, volume: Double) {
        volumeByStream[stream] = volume
    }

    /** Every [setCaptureDevice] call, in order. */
    val captureDevices = mutableListOf<MediaDeviceId?>()

    /** The speech the voice detector reports; a test sets it, and [voiceActivity] collectors see it. */
    val speech = MutableStateFlow(false)

    /** Every gate [speech] was asked about, in order. */
    val speechGates = mutableListOf<VoiceGate.VoiceActivity>()

    /** The levels the latest [speech] call was handed. */
    var speechLevels: Flow<Double>? = null
        private set

    /** How many [speech] collectors run now. */
    var voiceListeners: Int = 0
        private set

    override fun speech(gate: VoiceGate.VoiceActivity, levels: Flow<Double>): Flow<Boolean> {
        speechGates += gate
        speechLevels = levels
        return speech.onStart { voiceListeners++ }.onCompletion { voiceListeners-- }
    }

    override fun setCaptureDevice(device: MediaDeviceId?) {
        captureDevices += device
    }
}

/** One call log entry this device wrote. */
internal data class LoggedCall(val roomId: RoomId, val change: CallChange, val boundary: Boolean)

/** Call log that records what the service writes. */
internal class RecordingCallLog : CallLog {
    val entries = mutableListOf<LoggedCall>()

    override suspend fun write(roomId: RoomId, change: CallChange, boundary: Boolean) {
        entries += LoggedCall(roomId, change, boundary)
    }
}

/** A well-formed 64-hex-char device id for test device [n]. */
internal fun deviceIdOf(n: Int): PeerId = PeerId(n.toString(16).padStart(64, '0'))
