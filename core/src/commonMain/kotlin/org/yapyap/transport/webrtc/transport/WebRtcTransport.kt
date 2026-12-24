package org.yapyap.transport.webrtc.transport

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.mapNotNull
import org.yapyap.protocol.LocalSourceId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.BinaryEnvelope
import org.yapyap.protocol.envelopes.WebRtcSignal
import org.yapyap.transport.session.SessionTransport
import org.yapyap.transport.webrtc.types.FileChannelId
import org.yapyap.transport.webrtc.types.OutgoingWebRtcSignal
import org.yapyap.transport.webrtc.types.WebRtcConnectionStats
import org.yapyap.transport.webrtc.types.WebRtcFileChannelEvent
import org.yapyap.transport.webrtc.types.WebRtcFileFrame
import org.yapyap.transport.webrtc.types.WebRtcReachability
import org.yapyap.transport.webrtc.types.WebRtcRemoteStreamEvent
import org.yapyap.transport.webrtc.types.WebRtcSessionState


internal interface WebRtcTransport : SessionTransport<PeerId> {
    // Data plane
    val incomingEnvelopes: Flow<WebRtcIncomingEnvelope>

    /** Raw fetch frames on per-fetch file channels (design §6.6): its own flow and buffer. */
    val incomingFileFrames: Flow<WebRtcFileFrame>

    /** Per-fetch file-channel lifecycle (open/close). */
    val fileChannelEvents: Flow<WebRtcFileChannelEvent>

    /**
     * The latest local reachability probe (which candidate kinds this network yields); null until the first
     * probe ends. The router folds it into its reach value.
     */
    val reachability: StateFlow<WebRtcReachability?>

    /** Signaling plane (OFFER/ANSWER/ICE/REFUSAL), each tagged with whether its own session may carry it. */
    val outgoingSignals: Flow<OutgoingWebRtcSignal>

    // Session lifecycle (peer connection), keyed by remote peer; the shared
    // SessionTransport contract (CONNECTED iff hasSession(peer), replayed values are
    // ground truth). Absence means no session was ever negotiated with that peer (or the
    // transport was stopped). Link-up reactions (outbox acceleration) are the router's,
    // made uniformly for every session transport.
    override val sessionStates: StateFlow<Map<PeerId, WebRtcSessionState>>

    /**
     * Current-state-then-updates for one peer: replays the stored state on collection
     * (when present) and follows its transitions. Race-free way to await usability —
     * a CONNECTED that lands before subscription is delivered immediately.
     */
    override fun sessionStatesOf(key: PeerId): Flow<WebRtcSessionState> =
        sessionStates.mapNotNull { it[key] }

    suspend fun start(deviceId: PeerId)
    suspend fun stop()

    // Session (transport)
    override suspend fun openSession(key: PeerId)
    suspend fun sendEnvelope(targetId: PeerId, envelope: BinaryEnvelope)
    override suspend fun closeSession(key: PeerId)
    suspend fun handleSignal(signal: WebRtcSignal)

    /**
     * Whether [signal] still speaks for the live session with its target. The router sends only those: a signal
     * waits its turn behind slower ones, and one whose session has ended since would only disturb the peer's
     * current session (docs/modules/webrtc-health.md §1). A refusal always does.
     */
    fun isCurrent(signal: WebRtcSignal): Boolean

    /**
     * True iff the envelope data channel to [peerId] is open and can carry data immediately.
     * False while a session is still negotiating or after it failed/closed. This is the
     * predicate transport-selection policy and WebRTC-only senders (typing indicators) rely on.
     */
    override fun hasSession(key: PeerId): Boolean

    // File fetch channels (one channel per fetch, raw frames, design §6.6)
    suspend fun openFileChannel(target: PeerId): FileChannelId
    suspend fun closeFileChannel(channel: FileChannelId)
    suspend fun sendFileFrame(channel: FileChannelId, payload: ByteArray)

    /**
     * Suspend until [channel]'s buffered amount drops at or below [thresholdBytes].
     * A closed channel returns at once. The wait is woken by the data channel's
     * low-threshold event, with a periodic re-read of the live amount as a safety net.
     */
    suspend fun awaitBufferedBelow(channel: FileChannelId, thresholdBytes: Long)

    /** Streams peers send us, started and ended (docs/modules/av/design.md §8.6); only their ids leave the backend. */
    val remoteStreamEvents: Flow<WebRtcRemoteStreamEvent>

    /** Sends [source] to [target] on its open session; as the backend's `attachTrack` does. */
    suspend fun attachTrack(target: PeerId, source: LocalSourceId)

    /** Pauses sending [source] to [target]; as the backend's `detachTrack` does. */
    suspend fun detachTrack(target: PeerId, source: LocalSourceId)

    /** One statistics snapshot of [peer]'s session; null without a session. */
    suspend fun stats(peer: PeerId): WebRtcConnectionStats?
}

internal data class WebRtcIncomingEnvelope(
    val source: PeerId,
    val envelope: BinaryEnvelope,
)
