package org.yapyap.transport.webrtc

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.yapyap.protocol.LocalSourceId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.BinaryEnvelope
import org.yapyap.protocol.envelopes.WebRtcSignal
import org.yapyap.protocol.envelopes.WebRtcSessionId
import org.yapyap.transport.webrtc.backend.WebRtcBackend
import org.yapyap.transport.webrtc.transport.WebRtcIncomingEnvelope
import org.yapyap.transport.webrtc.transport.WebRtcTransport
import org.yapyap.transport.webrtc.types.FILE_CHANNEL_PREFIX
import org.yapyap.transport.webrtc.types.FileChannelId
import org.yapyap.transport.webrtc.types.OutgoingWebRtcSignal
import org.yapyap.transport.webrtc.types.WebRtcConnectionStats
import org.yapyap.transport.webrtc.types.WebRtcEnvelopeFrame
import org.yapyap.transport.webrtc.types.WebRtcFileChannelEvent
import org.yapyap.transport.webrtc.types.WebRtcFileFrame
import org.yapyap.transport.webrtc.types.WebRtcReachability
import org.yapyap.transport.webrtc.types.WebRtcRemoteStreamEvent
import org.yapyap.transport.webrtc.types.WebRtcSessionEvent
import org.yapyap.transport.webrtc.types.WebRtcSessionState
import kotlin.uuid.Uuid

/** Recording fake — no WebRTC stack; satisfies all flows and records API usage. */
internal class RecordingWebRtcTransport : WebRtcTransport {

    private val incomingEnvelopesMutable = MutableSharedFlow<WebRtcIncomingEnvelope>(extraBufferCapacity = 64)
    private val incomingFileFramesMutable = MutableSharedFlow<WebRtcFileFrame>(extraBufferCapacity = 256)
    private val fileChannelEventsMutable = MutableSharedFlow<WebRtcFileChannelEvent>(extraBufferCapacity = 64)
    private val outgoingSignalsMutable = MutableSharedFlow<OutgoingWebRtcSignal>(extraBufferCapacity = 64)
    private val sessionStatesMutable = MutableStateFlow<Map<PeerId, WebRtcSessionState>>(emptyMap())
    private val remoteStreamEventsMutable = MutableSharedFlow<WebRtcRemoteStreamEvent>(extraBufferCapacity = 64)

    override val incomingEnvelopes = incomingEnvelopesMutable.asSharedFlow()
    override val remoteStreamEvents = remoteStreamEventsMutable.asSharedFlow()
    override val incomingFileFrames = incomingFileFramesMutable.asSharedFlow()
    override val fileChannelEvents = fileChannelEventsMutable.asSharedFlow()
    override val outgoingSignals = outgoingSignalsMutable.asSharedFlow()
    val reachabilityMutable = MutableStateFlow<WebRtcReachability?>(null)
    override val reachability: StateFlow<WebRtcReachability?> = reachabilityMutable.asStateFlow()
    override val sessionStates: StateFlow<Map<PeerId, WebRtcSessionState>> = sessionStatesMutable.asStateFlow()

    val startCalls = mutableListOf<PeerId>()
    val stopCalls = mutableListOf<Unit>()
    val openSessionCalls = mutableListOf<PeerId>()
    val sendEnvelopeCalls = mutableListOf<Pair<PeerId, BinaryEnvelope>>()
    /** One-shot: the next sendEnvelope call throws this instead of succeeding. */
    var sendEnvelopeFailure: Exception? = null
    val closeSessionCalls = mutableListOf<PeerId>()
    val handleSignalCalls = mutableListOf<WebRtcSignal>()

    val hasSessionCalls = mutableListOf<PeerId>()
    val openFileChannelCalls = mutableListOf<PeerId>()
    val openedChannels = mutableListOf<FileChannelId>()
    val closeFileChannelCalls = mutableListOf<FileChannelId>()
    val sendFileFrameCalls = mutableListOf<Pair<FileChannelId, ByteArray>>()
    val awaitBufferedCalls = mutableListOf<Pair<FileChannelId, Long>>()

    /**
     * Every file frame sent and channel closed, in call order. Unlike the lists above these are
     * safe to consume while concurrent fetches keep sending (a pump forwarding to another node).
     */
    val sentFileFrames = Channel<Pair<FileChannelId, ByteArray>>(Channel.UNLIMITED)
    val closedFileChannels = Channel<FileChannelId>(Channel.UNLIMITED)
    private val fileCallsGuard = Mutex()

    /** Peers whose simulated envelope data channel is OPEN; only these report hasSession == true. */
    private val openChannelPeers = mutableSetOf<PeerId>()

    /** Every attachTrack call as (target, source), in call order. */
    val attachedTracks = mutableListOf<Pair<PeerId, LocalSourceId>>()

    /** Every detachTrack call as (target, source), in call order. */
    val detachedTracks = mutableListOf<Pair<PeerId, LocalSourceId>>()

    /** The source of every attachTrack and detachTrack call, in call order. */
    val trackCalls = mutableListOf<LocalSourceId>()

    override suspend fun attachTrack(target: PeerId, source: LocalSourceId) {
        trackCalls += source
        attachedTracks += target to source
    }

    override suspend fun detachTrack(target: PeerId, source: LocalSourceId) {
        trackCalls += source
        detachedTracks += target to source
    }

    /** What [stats] returns per peer; a peer without an entry has no session (null). */
    val statsByPeer = mutableMapOf<PeerId, WebRtcConnectionStats>()

    override suspend fun stats(peer: PeerId): WebRtcConnectionStats? = statsByPeer[peer]

    override suspend fun start(deviceId: PeerId) {
        startCalls.add(deviceId)
    }

    override suspend fun stop() {
        stopCalls.add(Unit)
    }

    private val openCount = MutableStateFlow(0)

    override suspend fun openSession(key: PeerId) {
        openSessionCalls.add(key)
        openCount.update { it + 1 }
    }

    /** Waits until [openSession] was asked for [peer]. */
    suspend fun awaitOpenSession(peer: PeerId) {
        openCount.first { peer in openSessionCalls }
    }

    /**
     * Simulates the envelope data channel reaching OPEN for [peer]; hasSession(peer)
     * becomes true. Deliberately separate from [openSession]: like the real backend,
     * opening a session never synchronously opens the channel — usability arrives
     * later (and is what the CONNECTED state reports).
     */
    fun simulateEnvelopeChannelOpen(peer: PeerId) {
        openChannelPeers.add(peer)
    }

    /** Peers whose open session has lost its connection for now. */
    val inDoubt = mutableSetOf<PeerId>()

    override fun isInDoubt(key: PeerId): Boolean = key in inDoubt

    /** Simulates the envelope data channel closing for [peer]; hasSession(peer) becomes false. */
    fun simulateEnvelopeChannelClosed(peer: PeerId) {
        openChannelPeers.remove(peer)
    }

    /** Runs before each send of an envelope goes through, to hold it up. */
    var beforeSend: suspend () -> Unit = {}

    override suspend fun sendEnvelope(targetId: PeerId, envelope: BinaryEnvelope) {
        beforeSend()
        sendEnvelopeCalls.add(targetId to envelope)
        sendEnvelopeFailure?.let {
            sendEnvelopeFailure = null
            throw it
        }
    }

    override suspend fun closeSession(key: PeerId) {
        closeSessionCalls.add(key)
        simulateEnvelopeChannelClosed(key)
    }

    override suspend fun handleSignal(signal: WebRtcSignal) {
        handleSignalCalls.add(signal)
    }

    /** Sessions a test has ended: their signals are no longer current. */
    val endedSessions = mutableSetOf<WebRtcSessionId>()

    override fun isCurrent(signal: WebRtcSignal): Boolean = signal.sourceSession !in endedSessions

    /** Emits [signal] as if the backend produced it. */
    suspend fun emitOutgoingSignal(signal: OutgoingWebRtcSignal) = outgoingSignalsMutable.emit(signal)

    /** Emits [event] as if the backend reported a remote stream starting or ending. */
    suspend fun emitRemoteStream(event: WebRtcRemoteStreamEvent) = remoteStreamEventsMutable.emit(event)

    override fun hasSession(key: PeerId): Boolean {
        hasSessionCalls.add(key)
        return key in openChannelPeers
    }

    override suspend fun openFileChannel(target: PeerId): FileChannelId {
        openFileChannelCalls.add(target)
        // Concurrent fetches open channels at once: labels must stay unique.
        val id = FileChannelId(target, "${FILE_CHANNEL_PREFIX}fake-${Uuid.random()}")
        fileCallsGuard.withLock { openedChannels.add(id) }
        return id
    }

    override suspend fun closeFileChannel(channel: FileChannelId) {
        fileCallsGuard.withLock { closeFileChannelCalls.add(channel) }
        closedFileChannels.trySend(channel)
        fileChannelEventsMutable.tryEmit(WebRtcFileChannelEvent.Removed(channel))
    }

    override suspend fun sendFileFrame(channel: FileChannelId, payload: ByteArray) {
        fileCallsGuard.withLock { sendFileFrameCalls.add(channel to payload) }
        sentFileFrames.trySend(channel to payload)
    }

    override suspend fun awaitBufferedBelow(channel: FileChannelId, thresholdBytes: Long) {
        awaitBufferedCalls.add(channel to thresholdBytes)
        // No real backpressure: the buffer is always below the threshold.
    }

    fun tryEmitFileFrame(frame: WebRtcFileFrame): Boolean = incomingFileFramesMutable.tryEmit(frame)

    fun tryEmitFileChannelEvent(event: WebRtcFileChannelEvent): Boolean = fileChannelEventsMutable.tryEmit(event)

    fun tryEmitOutgoingSignal(outgoing: OutgoingWebRtcSignal): Boolean =
        outgoingSignalsMutable.tryEmit(outgoing)

    /** Records the last-known session state for [state]'s peer, mirroring the real transport. */
    fun setSessionState(state: WebRtcSessionState) {
        sessionStatesMutable.update { it + (state.peerId to state) }
    }
}

/** Recording lower-level WebRTC backend. */
internal class RecordingWebRtcBackend : WebRtcBackend {

    private val outgoingSignalsMutable = MutableSharedFlow<OutgoingWebRtcSignal>(extraBufferCapacity = 64)
    private val incomingEnvelopeFramesMutable = MutableSharedFlow<WebRtcEnvelopeFrame>(extraBufferCapacity = 256)
    private val incomingFileFramesMutable = MutableSharedFlow<WebRtcFileFrame>(extraBufferCapacity = 256)
    private val sessionEventsMutable = MutableSharedFlow<WebRtcSessionEvent>(extraBufferCapacity = 64)
    private val fileChannelEventsMutable = MutableSharedFlow<WebRtcFileChannelEvent>(extraBufferCapacity = 64)
    private val remoteStreamEventsMutable = MutableSharedFlow<WebRtcRemoteStreamEvent>(extraBufferCapacity = 64)

    override val outgoingSignals = outgoingSignalsMutable.asSharedFlow()
    val reachabilityMutable = MutableStateFlow<WebRtcReachability?>(null)
    override val reachability: StateFlow<WebRtcReachability?> = reachabilityMutable.asStateFlow()
    override val incomingEnvelopeFrames = incomingEnvelopeFramesMutable.asSharedFlow()
    override val incomingFileFrames = incomingFileFramesMutable.asSharedFlow()
    override val sessionEvents = sessionEventsMutable.asSharedFlow()
    override val fileChannelEvents = fileChannelEventsMutable.asSharedFlow()
    override val remoteStreamEvents = remoteStreamEventsMutable.asSharedFlow()

    val startCalls = mutableListOf<PeerId>()
    val stopCalls = mutableListOf<Unit>()
    val openSessionCalls = mutableListOf<PeerId>()
    val handleRemoteSignalCalls = mutableListOf<WebRtcSignal>()
    val closeSessionCalls = mutableListOf<PeerId>()
    val sendEnvelopeCalls = mutableListOf<Pair<PeerId, ByteArray>>()
    val hasSessionCalls = mutableListOf<PeerId>()
    val openFileChannelCalls = mutableListOf<PeerId>()
    val openedChannels = mutableListOf<FileChannelId>()
    val closeFileChannelCalls = mutableListOf<FileChannelId>()
    val sendFileFrameCalls = mutableListOf<Pair<FileChannelId, ByteArray>>()
    val awaitBufferedCalls = mutableListOf<Pair<FileChannelId, Long>>()
    private val openFileChannels = mutableSetOf<FileChannelId>()
    private var nextChannelIndex = 0

    /** Peers whose simulated envelope data channel is OPEN; only these report hasSession == true. */
    private val openChannelPeers = mutableSetOf<PeerId>()

    override suspend fun start(localDevice: PeerId) {
        startCalls.add(localDevice)
    }

    override suspend fun stop() {
        stopCalls.add(Unit)
    }

    override suspend fun openSession(target: PeerId) {
        openSessionCalls.add(target)
    }

    /** Simulates the envelope data channel reaching OPEN for [peer]; hasSession(peer) becomes true. */
    fun simulateEnvelopeChannelOpen(peer: PeerId) {
        openChannelPeers.add(peer)
    }

    override suspend fun handleRemoteSignal(signal: WebRtcSignal) {
        handleRemoteSignalCalls.add(signal)
    }

    override fun isInDoubt(target: PeerId): Boolean = false

    override fun isCurrent(signal: WebRtcSignal): Boolean = true

    override fun hasSession(target: PeerId): Boolean {
        hasSessionCalls.add(target)
        return target in openChannelPeers
    }

    override suspend fun closeSession(target: PeerId) {
        closeSessionCalls.add(target)
        openChannelPeers.remove(target)
        val ids = openFileChannels.filter { it.peer == target }.toList()
        openFileChannels.removeAll { it.peer == target }
        for (id in ids) {
            fileChannelEventsMutable.tryEmit(WebRtcFileChannelEvent.Removed(id))
        }
    }

    override suspend fun sendEnvelope(target: PeerId, payload: ByteArray) {
        sendEnvelopeCalls.add(target to payload)
    }

    override suspend fun openFileChannel(target: PeerId): FileChannelId {
        openFileChannelCalls.add(target)
        val id = FileChannelId(target, "${FILE_CHANNEL_PREFIX}fake-${nextChannelIndex++}")
        openFileChannels.add(id)
        openedChannels.add(id)
        fileChannelEventsMutable.tryEmit(WebRtcFileChannelEvent.Adding(id))
        fileChannelEventsMutable.tryEmit(WebRtcFileChannelEvent.Active(id))
        return id
    }

    override suspend fun closeFileChannel(channel: FileChannelId) {
        closeFileChannelCalls.add(channel)
        openFileChannels.remove(channel)
        fileChannelEventsMutable.tryEmit(WebRtcFileChannelEvent.Removed(channel))
    }

    override suspend fun attachTrack(target: PeerId, source: LocalSourceId) = Unit

    override suspend fun detachTrack(target: PeerId, source: LocalSourceId) = Unit

    override suspend fun stats(peer: PeerId): WebRtcConnectionStats? = null

    override suspend fun sendFileFrame(channel: FileChannelId, payload: ByteArray) {
        sendFileFrameCalls.add(channel to payload)
    }

    override suspend fun awaitBufferedBelow(channel: FileChannelId, thresholdBytes: Long) {
        awaitBufferedCalls.add(channel to thresholdBytes)
    }

    fun tryEmitSessionEvent(e: WebRtcSessionEvent): Boolean = sessionEventsMutable.tryEmit(e)

    fun tryEmitFileFrame(frame: WebRtcFileFrame): Boolean = incomingFileFramesMutable.tryEmit(frame)

    fun tryEmitEnvelopeFrame(frame: WebRtcEnvelopeFrame): Boolean = incomingEnvelopeFramesMutable.tryEmit(frame)
}
