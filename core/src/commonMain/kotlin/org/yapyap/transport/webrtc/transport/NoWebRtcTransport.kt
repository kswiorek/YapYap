package org.yapyap.transport.webrtc.transport

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import org.yapyap.protocol.LocalSourceId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.BinaryEnvelope
import org.yapyap.protocol.envelopes.WebRtcSignal
import org.yapyap.transport.webrtc.types.FileChannelId
import org.yapyap.transport.webrtc.types.OutgoingWebRtcSignal
import org.yapyap.transport.webrtc.types.WebRtcConnectionStats
import org.yapyap.transport.webrtc.types.WebRtcFileChannelEvent
import org.yapyap.transport.webrtc.types.WebRtcFileFrame
import org.yapyap.transport.webrtc.types.WebRtcReachability
import org.yapyap.transport.webrtc.types.WebRtcRemoteStreamEvent
import org.yapyap.transport.webrtc.types.WebRtcSessionState

/**
 * The direct path of a node that has none: a headless relay (docs/modules/headless/plan.md §4), which builds no WebRTC engine
 * or media stack. Its reachability reads as no usable candidate, so the router reports the direct path `UNAVAILABLE`
 * and never opens a session; incoming signals are dropped; no session, stream or envelope ever appears. Anything that
 * needs a session fails at once.
 */
internal class NoWebRtcTransport : WebRtcTransport {
    override val incomingEnvelopes: Flow<WebRtcIncomingEnvelope> = emptyFlow()
    override val incomingFileFrames: Flow<WebRtcFileFrame> = emptyFlow()
    override val fileChannelEvents: Flow<WebRtcFileChannelEvent> = emptyFlow()
    override val reachability: StateFlow<WebRtcReachability?> =
        MutableStateFlow(WebRtcReachability(host = false, reflexive = false, symmetricNat = false, relay = false))
            .asStateFlow()
    override val outgoingSignals: Flow<OutgoingWebRtcSignal> = emptyFlow()
    override val sessionStates: StateFlow<Map<PeerId, WebRtcSessionState>> =
        MutableStateFlow(emptyMap<PeerId, WebRtcSessionState>()).asStateFlow()
    override val remoteStreamEvents: Flow<WebRtcRemoteStreamEvent> = emptyFlow()

    override suspend fun start(deviceId: PeerId) = Unit
    override suspend fun stop() = Unit
    override suspend fun openSession(key: PeerId): Unit = unavailable()
    override suspend fun sendEnvelope(targetId: PeerId, envelope: BinaryEnvelope): Unit = unavailable()
    override suspend fun closeSession(key: PeerId) = Unit
    override suspend fun handleSignal(signal: WebRtcSignal) = Unit
    override fun isCurrent(signal: WebRtcSignal): Boolean = false
    override fun hasSession(key: PeerId): Boolean = false
    override suspend fun openFileChannel(target: PeerId): FileChannelId = unavailable()
    override suspend fun closeFileChannel(channel: FileChannelId) = Unit
    override suspend fun sendFileFrame(channel: FileChannelId, payload: ByteArray): Unit = unavailable()
    override suspend fun awaitBufferedBelow(channel: FileChannelId, thresholdBytes: Long) = Unit
    override suspend fun attachTrack(target: PeerId, source: LocalSourceId): Unit = unavailable()
    override suspend fun detachTrack(target: PeerId, source: LocalSourceId) = Unit
    override suspend fun stats(peer: PeerId): WebRtcConnectionStats? = null

    private fun unavailable(): Nothing = throw IllegalStateException("This node has no direct path (headless relay)")
}
