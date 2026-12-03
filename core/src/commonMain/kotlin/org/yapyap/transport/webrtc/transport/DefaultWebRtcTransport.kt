package org.yapyap.transport.webrtc.transport

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.BinaryEnvelope
import org.yapyap.protocol.envelopes.WebRtcSignal
import org.yapyap.protocol.envelopes.WebRtcSignalKind
import org.yapyap.transport.TransportException
import org.yapyap.transport.webrtc.backend.WebRtcBackend
import org.yapyap.transport.webrtc.types.FileChannelId
import org.yapyap.transport.webrtc.types.WebRtcDataFrame
import org.yapyap.transport.webrtc.types.WebRtcDataType
import org.yapyap.transport.webrtc.types.WebRtcFileChannelEvent
import org.yapyap.transport.webrtc.types.WebRtcFileFrame
import org.yapyap.transport.webrtc.types.WebRtcSessionEvent
import org.yapyap.transport.webrtc.types.WebRtcSessionPhase
import org.yapyap.transport.webrtc.types.WebRtcSessionState

internal class DefaultWebRtcTransport(
    private val backend: WebRtcBackend,
) : WebRtcTransport {

    private val incomingEnvelopeFlow = MutableSharedFlow<WebRtcIncomingEnvelope>(extraBufferCapacity = 64)
    private val incomingFileFrameFlow = MutableSharedFlow<WebRtcFileFrame>(extraBufferCapacity = 256)
    private val fileChannelEventFlow = MutableSharedFlow<WebRtcFileChannelEvent>(extraBufferCapacity = 64)
    private val sessionStateMap = MutableStateFlow<Map<PeerId, WebRtcSessionState>>(emptyMap())
    private val outgoingBootstrapSignalFlow = MutableSharedFlow<WebRtcSignal>(extraBufferCapacity = 64)

    override val incomingEnvelopes: Flow<WebRtcIncomingEnvelope> = incomingEnvelopeFlow.asSharedFlow()
    override val incomingFileFrames: Flow<WebRtcFileFrame> = incomingFileFrameFlow.asSharedFlow()
    override val fileChannelEvents: Flow<WebRtcFileChannelEvent> = fileChannelEventFlow.asSharedFlow()
    override val sessionStates: StateFlow<Map<PeerId, WebRtcSessionState>> = sessionStateMap.asStateFlow()
    override val outgoingBootstrapSignals: Flow<WebRtcSignal> = outgoingBootstrapSignalFlow.asSharedFlow()

    private var started = false
    private var localDevice: PeerId? = null
    private var scope: CoroutineScope? = null

    private var backendSignalJob: Job? = null
    private var backendDataJob: Job? = null
    private var backendFileDataJob: Job? = null
    private var backendSessionEventsJob: Job? = null
    private var backendFileChannelEventsJob: Job? = null

    /**
     * Single writer of per-peer session state: every backend transition lands here, so
     * one peer's update can never clobber another's and the stored state is always the
     * latest transition for that peer. Terminal states (CLOSED/REJECTED/FAILED) are kept
     * — the map holds last-known state, not just live sessions.
     */
    private fun updateSessionState(state: WebRtcSessionState) {
        sessionStateMap.update { it + (state.peerId to state) }
    }

    override suspend fun start(deviceId: PeerId) {
        check(!started) { "WebRTC transport is already started" }
        backend.start(deviceId)
        val localScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scope = localScope

        this.localDevice = deviceId

        val backendSignalsCollectorReady = CompletableDeferred<Unit>()

        backendSignalJob = localScope.launch(start = CoroutineStart.UNDISPATCHED) {
            backend.outgoingSignals
                .onStart { backendSignalsCollectorReady.complete(Unit) }
                .collect { signal -> outgoingBootstrapSignalFlow.emit(signal) }
        }

        backendDataJob = localScope.launch(start = CoroutineStart.UNDISPATCHED) {
            backend.incomingDataFrames.collect { frame ->
                handleIncomingFrame(frame)
            }
        }

        backendFileDataJob = localScope.launch(start = CoroutineStart.UNDISPATCHED) {
            // Own collector and buffer: a stalled file consumer never delays envelopes.
            backend.incomingFileFrames.collect { frame ->
                incomingFileFrameFlow.emit(frame)
            }
        }

        backendSessionEventsJob = localScope.launch(start = CoroutineStart.UNDISPATCHED) {
            backend.sessionEvents.collect { event ->
                when (event) {
                    is WebRtcSessionEvent.Connecting -> {
                        updateSessionState(
                            WebRtcSessionState(
                                peerId = event.peer,
                                phase = WebRtcSessionPhase.NEGOTIATING,
                            )
                        )
                        AppLog.debug(
                            component = LogComponent.WEBRTC_TRANSPORT,
                            event = LogEvent.SESSION_STATE_CHANGED,
                            message = "WebRTC session negotiating",
                            fields = mapOf("peer" to event.peer, "phase" to WebRtcSessionPhase.NEGOTIATING.name),
                        )
                    }

                    is WebRtcSessionEvent.Connected -> {
                        updateSessionState(
                            WebRtcSessionState(
                                peerId = event.peer,
                                phase = WebRtcSessionPhase.CONNECTED,
                            )
                        )
                        AppLog.info(
                            component = LogComponent.WEBRTC_TRANSPORT,
                            event = LogEvent.SESSION_STATE_CHANGED,
                            message = "WebRTC session connected",
                            fields = mapOf("peer" to event.peer, "phase" to WebRtcSessionPhase.CONNECTED.name),
                        )
                    }

                    is WebRtcSessionEvent.Closed -> {
                        updateSessionState(
                            WebRtcSessionState(
                                peerId = event.peer,
                                phase = WebRtcSessionPhase.CLOSED,
                            )
                        )
                        AppLog.info(
                            component = LogComponent.WEBRTC_TRANSPORT,
                            event = LogEvent.SESSION_STATE_CHANGED,
                            message = "WebRTC session closed",
                            fields = mapOf("peer" to event.peer, "phase" to WebRtcSessionPhase.CLOSED.name),
                        )
                    }

                    is WebRtcSessionEvent.Rejected -> {
                        updateSessionState(
                            WebRtcSessionState(
                                peerId = event.peer,
                                phase = WebRtcSessionPhase.REJECTED,
                                reason = event.reason,
                            )
                        )
                        AppLog.info(
                            component = LogComponent.WEBRTC_TRANSPORT,
                            event = LogEvent.SESSION_STATE_CHANGED,
                            message = "WebRTC session rejected",
                            fields = mapOf("peer" to event.peer, "reason" to event.reason),
                        )
                    }

                    is WebRtcSessionEvent.Failed -> {
                        updateSessionState(
                            WebRtcSessionState(
                                peerId = event.peer,
                                phase = WebRtcSessionPhase.FAILED,
                                reason = event.reason,
                            )
                        )
                        AppLog.warn(
                            component = LogComponent.WEBRTC_TRANSPORT,
                            event = LogEvent.SESSION_FAILED,
                            message = "WebRTC session failed",
                            fields = mapOf("peer" to event.peer, "reason" to event.reason),
                        )
                    }
                }
            }
        }

        backendFileChannelEventsJob = localScope.launch(start = CoroutineStart.UNDISPATCHED) {
            backend.fileChannelEvents.collect { event -> fileChannelEventFlow.emit(event) }
        }

        backendSignalsCollectorReady.await()

        started = true
        AppLog.info(
            component = LogComponent.WEBRTC_TRANSPORT,
            event = LogEvent.STARTED,
            message = "WebRTC transport started",
            fields = mapOf("deviceId" to deviceId),
        )
    }

    override suspend fun stop() {
        if (!started) return
        backendSignalJob?.cancel()
        backendDataJob?.cancel()
        backendFileDataJob?.cancel()
        backendSessionEventsJob?.cancel()
        backendFileChannelEventsJob?.cancel()
        backendSignalJob = null
        backendDataJob = null
        backendFileDataJob = null
        backendSessionEventsJob = null
        backendFileChannelEventsJob = null

        sessionStateMap.value = emptyMap()

        scope?.cancel()
        scope = null

        runCatching { backend.stop() }

        localDevice = null
        started = false
        AppLog.info(
            component = LogComponent.WEBRTC_TRANSPORT,
            event = LogEvent.STOPPED,
            message = "WebRTC transport stopped",
        )
    }

    override suspend fun openSession(key: PeerId) {
        check(started) { "WebRTC transport must be started before opening session" }
        backend.openSession(target = key)
    }

    override suspend fun sendEnvelope(targetId: PeerId, envelope: BinaryEnvelope) {
        check(started) { "WebRTC transport must be started before sending data" }
        val local = requireNotNull(localDevice) { "Local device is not available" }
        val payload = envelope.encode()
        backend.sendData(
            WebRtcDataFrame(
                source = local,
                target = targetId,
                dataType = WebRtcDataType.ENVELOPE_BINARY,
                payload = payload,
            )
        )
    }

    override suspend fun closeSession(key: PeerId) {
        check(started) { "WebRTC transport must be started before closing session" }
        backend.closeSession(key)
    }

    override suspend fun openFileChannel(target: PeerId): FileChannelId {
        check(started) { "WebRTC transport must be started before opening file channel" }
        return backend.openFileChannel(target)
    }

    override suspend fun closeFileChannel(channel: FileChannelId) {
        check(started) { "WebRTC transport must be started before closing file channel" }
        backend.closeFileChannel(channel)
    }

    override suspend fun sendFileFrame(channel: FileChannelId, payload: ByteArray) {
        check(started) { "WebRTC transport must be started before sending file frame" }
        backend.sendFileFrame(channel, payload)
    }

    override suspend fun awaitBufferedBelow(channel: FileChannelId, thresholdBytes: Long) =
        backend.awaitBufferedBelow(channel, thresholdBytes)

    override suspend fun handleBootstrapSignal(signal: WebRtcSignal) {
        val local = requireNotNull(localDevice) { "Local device is not available" }
        if (signal.target != local) {
            throw TransportException.WebRtcException.WrongTargetException(signal.target)
        }
        backend.handleRemoteSignal(signal)
        // State ownership lives in the backend: inbound OFFER surfaces as Connecting and
        // inbound REJECT as Rejected via sessionEvents, so no state is written here — the
        // signals are only observed for logging.
        when (signal.kind) {
            WebRtcSignalKind.OFFER -> {
                AppLog.debug(
                    component = LogComponent.WEBRTC_TRANSPORT,
                    event = LogEvent.SIGNAL_INBOUND_HANDLED,
                    message = "Handled inbound OFFER signal",
                    fields = mapOf("source" to signal.source),
                )
            }

            WebRtcSignalKind.REJECT -> {
                AppLog.debug(
                    component = LogComponent.WEBRTC_TRANSPORT,
                    event = LogEvent.SIGNAL_INBOUND_HANDLED,
                    message = "Handled inbound REJECT signal",
                    fields = mapOf("source" to signal.source),
                )
            }

            else -> {
                AppLog.debug(
                    component = LogComponent.WEBRTC_TRANSPORT,
                    event = LogEvent.SIGNAL_INBOUND_HANDLED,
                    message = "Handled inbound WebRTC signal",
                    fields = mapOf("kind" to signal.kind.name, "source" to signal.source),
                )
            }
        }
    }

    override fun hasSession(key: PeerId): Boolean {
        return backend.hasSession(key)
    }

    private suspend fun handleIncomingFrame(frame: WebRtcDataFrame) {
        when (frame.dataType) {
            WebRtcDataType.ENVELOPE_BINARY -> {
                val envelope = try {
                    BinaryEnvelope.decode(frame.payload)
                } catch (e: Exception) {
                    throw TransportException.WebRtcException.DecodeError("BinaryEnvelope decode error: ${e.message}")
                }
                incomingEnvelopeFlow.emit(
                    WebRtcIncomingEnvelope(
                        source = frame.source,
                        envelope = envelope,
                    )
                )
            }

            WebRtcDataType.FILE_DATA -> {
                // The backend surfaces file bytes on incomingFileFrames, never here.
                AppLog.warn(
                    component = LogComponent.WEBRTC_TRANSPORT,
                    event = LogEvent.SIGNAL_INBOUND_HANDLED,
                    message = "Ignoring FILE_DATA on the envelope data path",
                    fields = mapOf("peer" to frame.source),
                )
            }
        }
    }
}
