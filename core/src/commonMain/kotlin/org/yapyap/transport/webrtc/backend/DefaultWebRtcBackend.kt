package org.yapyap.transport.webrtc.backend

import io.ktor.client.webrtc.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.protocol.ByteReader
import org.yapyap.protocol.ByteWriter
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.WebRtcSignal
import org.yapyap.protocol.envelopes.WebRtcSignalKind
import org.yapyap.transport.TransportException
import org.yapyap.transport.network.NetworkChange
import org.yapyap.transport.network.NetworkMonitor
import org.yapyap.transport.webrtc.types.FILE_CHANNEL_PREFIX
import org.yapyap.transport.webrtc.types.FileChannelId
import org.yapyap.transport.webrtc.types.WebRtcDataFrame
import org.yapyap.transport.webrtc.types.WebRtcDataType
import org.yapyap.transport.webrtc.types.WebRtcFileChannelEvent
import org.yapyap.transport.webrtc.types.WebRtcFileFrame
import org.yapyap.transport.webrtc.types.WebRtcSessionEvent
import kotlin.concurrent.Volatile
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.uuid.Uuid

/**
 * The WebRTC backend, common to every platform, on the Ktor WebRTC client. One peer connection per remote
 * device carries the envelope channel and the per-fetch file channels; perfect negotiation (the device with
 * the larger id is polite) settles glare. Ktor types stay inside this class.
 *
 * The engine comes from [engineFactory] (the platform's), built at [start] and closed at [stop]: the
 * backend never builds one itself.
 *
 * Session repair: a connection that fails or closes, or loses its envelope channel, is torn down and
 * forgotten, so the next [openSession] builds a fresh one. A connection that stays disconnected for
 * [WebRtcBackendConfig.disconnectedGrace], and every live one when [networkMonitor] reports a new network
 * (online again, switched, woke from sleep), gets an ICE restart instead: the renegotiation keeps its
 * channels, so file fetches survive a network change.
 */
internal class DefaultWebRtcBackend(
    private val config: StateFlow<WebRtcBackendConfig>,
    private val engineFactory: () -> WebRtcEngine,
    private val networkMonitor: NetworkMonitor?,
) : WebRtcBackend {

    private val outgoingSignalFlow = MutableSharedFlow<WebRtcSignal>(extraBufferCapacity = 64)
    private val incomingDataFlow = MutableSharedFlow<WebRtcDataFrame>(extraBufferCapacity = 256)
    private val incomingFileFlow = MutableSharedFlow<WebRtcFileFrame>(extraBufferCapacity = 256)
    private val sessionEventFlow = MutableSharedFlow<WebRtcSessionEvent>(extraBufferCapacity = 64)
    private val fileChannelEventFlow = MutableSharedFlow<WebRtcFileChannelEvent>(extraBufferCapacity = 256)

    override val outgoingSignals: Flow<WebRtcSignal> = outgoingSignalFlow.asSharedFlow()
    override val incomingDataFrames: Flow<WebRtcDataFrame> = incomingDataFlow.asSharedFlow()
    override val incomingFileFrames: Flow<WebRtcFileFrame> = incomingFileFlow.asSharedFlow()
    override val sessionEvents: Flow<WebRtcSessionEvent> = sessionEventFlow.asSharedFlow()
    override val fileChannelEvents: Flow<WebRtcFileChannelEvent> = fileChannelEventFlow.asSharedFlow()

    @Volatile
    private var localDevice: PeerId? = null

    @Volatile
    private var engine: WebRtcEngine? = null

    @Volatile
    private var scope: CoroutineScope? = null

    @Volatile
    private var fileInbox: FileChannelInbox? = null

    // Copy-on-write: few peers, and hasSession reads it from any thread without a lock.
    private val sessions = MutableStateFlow<Map<PeerId, Session>>(emptyMap())

    // Session creation suspends (the engine builds the connection), so get-or-create is serialized.
    private val sessionCreation = Mutex()

    // Ordered delivery: event handlers only trySend into a queue drained by one coroutine.
    // Each data channel's own receive buffer orders its messages; file channels feed the
    // [FileChannelInbox], so a stalled file consumer never delays envelopes.
    private val signalQueue = Channel<WebRtcSignal>(Channel.UNLIMITED)
    private val sessionEventQueue = Channel<WebRtcSessionEvent>(Channel.UNLIMITED)
    private val fileEventQueue = Channel<WebRtcFileChannelEvent>(Channel.UNLIMITED)

    override suspend fun start(localDevice: PeerId) {
        check(this.localDevice == null) { "WebRTC backend is already started" }
        this.localDevice = localDevice
        this.engine = engineFactory()
        val startedScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        this.scope = startedScope
        this.fileInbox = FileChannelInbox(startedScope) { frame -> incomingFileFlow.emit(frame) }
        networkMonitor?.let { monitor ->
            startedScope.launch {
                // The current state is the baseline; each new generation is a network change.
                monitor.state.drop(1).distinctUntilChangedBy { it.generation }.collect { state ->
                    // Offline: nothing to restart over; the connections fail or recover on their own.
                    if (state.change == NetworkChange.OFFLINE) return@collect
                    sessions.value.values.forEach { restartIce(it, "network ${state.change}") }
                }
            }
        }
        // One drainer per queue: handlers only trySend, never launch.
        startedScope.launch {
            for (signal in signalQueue) outgoingSignalFlow.emit(signal)
        }
        startedScope.launch {
            for (event in sessionEventQueue) sessionEventFlow.emit(event)
        }
        startedScope.launch {
            for (event in fileEventQueue) fileChannelEventFlow.emit(event)
        }
        AppLog.info(
            component = LogComponent.WEBRTC_BACKEND,
            event = LogEvent.STARTED,
            message = "WebRTC backend started",
            fields = mapOf("deviceId" to localDevice),
        )
    }

    override suspend fun stop() {
        val drainTimeout = config.value.drainChannelTimeout
        val live = sessions.getAndUpdate { emptyMap() }.values

        // Drain envelope channels so buffered LogOff/outbound data hits the wire first.
        live.forEach { it.drainEnvelopeChannel(drainTimeout) }
        live.forEach { it.dispose() }
        // A stop while backpressured releases the holders waiting in awaitBufferedBelow.
        fileInbox?.closeAll()
        fileInbox = null
        // Join the drainers first: their last events must not outlive the purge below.
        scope?.coroutineContext?.get(Job)?.cancelAndJoin()
        // Drop stale events so a restart does not replay pre-stop signals or channel events.
        while (signalQueue.tryReceive().isSuccess) Unit
        while (sessionEventQueue.tryReceive().isSuccess) Unit
        while (fileEventQueue.tryReceive().isSuccess) Unit
        scope = null
        closeQuietly("engine") { engine?.close() }
        engine = null
        localDevice = null
        AppLog.info(
            component = LogComponent.WEBRTC_BACKEND,
            event = LogEvent.STOPPED,
            message = "WebRTC backend stopped",
        )
    }

    override suspend fun openSession(target: PeerId) {
        val local = requireNotNull(localDevice) { "WebRTC backend must be started before opening session" }
        if (sessions.value.containsKey(target)) return
        val session = sessionCreation.withLock {
            if (sessions.value.containsKey(target)) return
            createSession(target)
        }

        session.signalMutex.withLock {
            if (session.disposed.value) return
            val channel = session.peerConnection.createDataChannel(envelopeChannelLabel(local, target)) {
                applyKind(config.value, WebRtcDataType.ENVELOPE_BINARY)
            }
            attachEnvelopeChannel(session, channel)
        }
        emitSessionEvent(WebRtcSessionEvent.Connecting(peer = target))

        AppLog.debug(
            component = LogComponent.WEBRTC_BACKEND,
            event = LogEvent.SESSION_STATE_CHANGED,
            message = "Opened outbound session (offerer); awaiting negotiation",
            fields = mapOf("peer" to target),
        )
    }

    override suspend fun handleRemoteSignal(signal: WebRtcSignal) {
        val local = requireNotNull(localDevice) { "WebRTC backend must be started before applying remote signal" }
        AppLog.debug(
            component = LogComponent.WEBRTC_BACKEND,
            event = LogEvent.SIGNAL_INBOUND_HANDLED,
            message = "Applying inbound WebRTC signal",
            fields = mapOf("kind" to signal.kind.name, "source" to signal.source),
        )
        when (signal.kind) {
            WebRtcSignalKind.OFFER -> handleRemoteOffer(local, signal)
            WebRtcSignalKind.ANSWER -> handleRemoteAnswer(signal)
            WebRtcSignalKind.ICE -> handleRemoteIce(signal)
            WebRtcSignalKind.REJECT -> {
                val reason = signal.payload.decodeToString().ifEmpty { "Remote reject" }
                teardownRemote(signal.source, reason, rejected = true)
            }

            WebRtcSignalKind.CANCEL ->
                teardownRemote(signal.source, "Remote ${signal.kind.name.lowercase()}")
        }
    }

    override fun hasSession(target: PeerId): Boolean =
        sessions.value[target]?.envelopeChannel?.state == WebRtc.DataChannel.State.OPEN

    override suspend fun closeSession(target: PeerId) {
        check(localDevice != null) { "WebRTC backend must be started before closing session" }
        val session = removeSession(target) ?: return
        session.signalMutex.withLock {
            session.dispose()
            emitSessionEvent(WebRtcSessionEvent.Closed(session.remotePeer))
        }
    }

    override suspend fun sendData(dataFrame: WebRtcDataFrame) {
        val local = checkNotNull(localDevice) { "WebRTC backend must be started before sending data" }
        require(dataFrame.source == local) { "Frame source mismatch for local device ${dataFrame.source}" }
        require(dataFrame.dataType == WebRtcDataType.ENVELOPE_BINARY) { "File bytes go through sendFileFrame" }
        val session = sessions.value[dataFrame.target] ?: error("Unknown session for target: ${dataFrame.target}")
        requirePayloadFits(dataFrame.payload)

        if (session.envelopeChannel?.state != WebRtc.DataChannel.State.OPEN) {
            awaitOpen(session.envelopeChannelOpen, "Channel", session.remotePeer)
        }
        val openChannel = session.envelopeChannel
            ?: error("No envelope channel available for target: ${dataFrame.target}")
        check(openChannel.state == WebRtc.DataChannel.State.OPEN) {
            "Data channel is not open for target: ${dataFrame.target}"
        }
        openChannel.send(dataFrame.payload)
        AppLog.debug(
            component = LogComponent.WEBRTC_BACKEND,
            event = LogEvent.SIGNAL_OUTBOUND_EMITTED,
            message = "Sent WebRTC data frame",
            fields = mapOf(
                "target" to dataFrame.target,
                "dataType" to dataFrame.dataType.name,
                "payloadSize" to dataFrame.payload.size,
            ),
        )
    }

    override suspend fun openFileChannel(target: PeerId): FileChannelId {
        check(localDevice != null) { "WebRTC backend must be started before opening file channel" }
        val session = sessions.value[target] ?: error("Unknown target: $target")
        val id = FileChannelId(target, "$FILE_CHANNEL_PREFIX${Uuid.random()}")
        session.signalMutex.withLock {
            if (session.disposed.value) error("Session disposed for target: $target")
            val channel = session.peerConnection.createDataChannel(id.label) {
                applyKind(config.value, WebRtcDataType.FILE_DATA)
            }
            // Its Open may already have been handled as an inbound channel's (attached, Adding and Active sent).
            if (session.fileChannel(id.label) !== channel) {
                attachFileChannel(session, channel)
                emitFileChannelEvent(WebRtcFileChannelEvent.Adding(id))
            }
            AppLog.debug(
                component = LogComponent.WEBRTC_BACKEND,
                event = LogEvent.SESSION_STATE_CHANGED,
                message = "Added file data channel",
                fields = mapOf("peer" to target, "channelLabel" to id.label),
            )
        }
        return id
    }

    override suspend fun closeFileChannel(channel: FileChannelId) {
        check(localDevice != null) { "WebRTC backend must be started before closing file channel" }
        // Inbound side first: frames still arriving are dropped, queued ones still go out.
        closeInbound(channel)
        val session = sessions.value[channel.peer]
        if (session != null) {
            session.signalMutex.withLock {
                session.takeFileChannel(channel.label)?.let { rtc ->
                    closeQuietly("file channel ${channel.label}") { rtc.close() }
                }
            }
        }
        AppLog.debug(
            component = LogComponent.WEBRTC_BACKEND,
            event = LogEvent.SESSION_STATE_CHANGED,
            message = "File data channel removed",
            fields = mapOf("peer" to channel.peer, "channelLabel" to channel.label),
        )
    }

    override suspend fun sendFileFrame(channel: FileChannelId, payload: ByteArray) {
        check(localDevice != null) { "WebRTC backend must be started before sending file frame" }
        requirePayloadFits(payload)
        val session = sessions.value[channel.peer] ?: error("Unknown target: ${channel.peer}")
        if (session.fileChannel(channel.label)?.state != WebRtc.DataChannel.State.OPEN) {
            awaitOpen(session.fileChannelOpen(channel.label), "File channel ${channel.label}", session.remotePeer)
        }
        val openChannel = session.fileChannel(channel.label)
            ?: error("No file channel ${channel.label} available for target: ${channel.peer}")
        check(openChannel.state == WebRtc.DataChannel.State.OPEN) {
            "File data channel is not open for target: ${channel.peer}"
        }
        openChannel.send(payload)
        AppLog.debug(
            component = LogComponent.WEBRTC_BACKEND,
            event = LogEvent.SIGNAL_OUTBOUND_EMITTED,
            message = "Sent WebRTC file frame",
            fields = mapOf(
                "target" to channel.peer,
                "channelLabel" to channel.label,
                "payloadSize" to payload.size,
            ),
        )
    }

    override suspend fun awaitBufferedBelow(channel: FileChannelId, thresholdBytes: Long) {
        require(thresholdBytes >= 0) { "threshold must be >= 0" }
        val session = sessions.value[channel.peer] ?: return
        // The low-threshold event fires when the amount crosses this threshold.
        session.fileChannel(channel.label)?.setBufferedAmountLowThreshold(thresholdBytes)
        fileInbox?.awaitBufferedBelow(channel, thresholdBytes) {
            // Read under the session lock: closes and teardown close the channel under it.
            session.signalMutex.withLock {
                if (session.disposed.value) null else session.fileChannel(channel.label)?.bufferedAmount
            }
        }
    }

    private suspend fun handleRemoteOffer(local: PeerId, signal: WebRtcSignal) {
        val remote = signal.source
        val polite = isPolite(local, remote)
        val session = sessionCreation.withLock {
            sessions.value[remote] ?: createSession(remote).also {
                AppLog.debug(
                    component = LogComponent.WEBRTC_BACKEND,
                    event = LogEvent.SESSION_STATE_CHANGED,
                    message = "Accepting inbound offer as answerer",
                    fields = mapOf("peer" to remote),
                )
            }
        }

        session.signalMutex.withLock {
            if (session.disposed.value) return@withLock
            val pc = session.peerConnection
            val state = pc.signalingState.value

            if (state == WebRtc.SignalingState.HAVE_LOCAL_OFFER) {
                if (!polite) {
                    AppLog.info(
                        component = LogComponent.WEBRTC_BACKEND,
                        event = LogEvent.SESSION_STATE_CHANGED,
                        message = "Glare: impolite, ignoring inbound offer",
                        fields = mapOf("peer" to remote, "local" to local, "state" to state.name),
                    )
                    return@withLock
                }
                AppLog.info(
                    component = LogComponent.WEBRTC_BACKEND,
                    event = LogEvent.SESSION_STATE_CHANGED,
                    message = "Glare: polite, rolling back local offer",
                    fields = mapOf("peer" to remote, "local" to local),
                )
                try {
                    pc.setLocalDescription(WebRtc.SessionDescription(WebRtc.SessionDescriptionType.ROLLBACK, ""))
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    failSession(session, "Rollback failed: ${e.message ?: e}")
                    return@withLock
                }
                // An envelope channel still negotiating goes with the rolled-back offer: the
                // remote's own channel arrives with its offer. An open one carries the session
                // and survives renegotiation.
                if (!session.envelopeIsOpen()) {
                    session.disposeEnvelopeChannel()
                    session.envelopeChannelOpen = CompletableDeferred()
                }
            }

            // A renegotiation of a live session keeps it CONNECTED: only a session whose envelope
            // channel is not open yet is (still) connecting.
            if (!session.envelopeIsOpen()) emitSessionEvent(WebRtcSessionEvent.Connecting(remote))

            val offer = WebRtc.SessionDescription(WebRtc.SessionDescriptionType.OFFER, signal.payload.decodeToString())
            val answer = try {
                pc.setRemoteDescription(offer)
                session.remoteDescriptionApplied = true
                drainPendingIce(session)
                pc.createAnswer().also { pc.setLocalDescription(it) }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                failSession(session, "Failed to answer remote offer: ${e.message ?: e}")
                return@withLock
            }

            emitSignal(
                WebRtcSignal(
                    kind = WebRtcSignalKind.ANSWER,
                    source = local,
                    target = remote,
                    payload = answer.sdp.encodeToByteArray(),
                )
            )
        }
    }

    private suspend fun handleRemoteAnswer(signal: WebRtcSignal) {
        val remote = signal.source
        val session = sessions.value[remote] ?: return
        session.signalMutex.withLock {
            if (session.disposed.value) return@withLock
            val state = session.peerConnection.signalingState.value
            if (state != WebRtc.SignalingState.HAVE_LOCAL_OFFER) {
                AppLog.warn(
                    component = LogComponent.WEBRTC_BACKEND,
                    event = LogEvent.SESSION_FAILED,
                    message = "Received ANSWER in unexpected signaling state; ignoring",
                    fields = mapOf("peer" to remote, "state" to state.name),
                )
                return@withLock
            }
            val answer =
                WebRtc.SessionDescription(WebRtc.SessionDescriptionType.ANSWER, signal.payload.decodeToString())
            try {
                session.peerConnection.setRemoteDescription(answer)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                failSession(session, "Failed to set remote answer: ${e.message ?: e}")
                return@withLock
            }
            session.remoteDescriptionApplied = true
            drainPendingIce(session)
            maybeRenegotiateLocked(session)
        }
    }

    private suspend fun handleRemoteIce(signal: WebRtcSignal) {
        val remote = signal.source
        val session = sessions.value[remote] ?: return
        val candidate = decodeIceCandidate(signal.payload) ?: return
        session.signalMutex.withLock {
            if (session.disposed.value) return@withLock
            if (session.remoteDescriptionApplied) {
                addIceQuietly(session, candidate)
            } else {
                session.pendingIceCandidates.add(candidate)
                AppLog.debug(
                    component = LogComponent.WEBRTC_BACKEND,
                    event = LogEvent.SIGNAL_INBOUND_HANDLED,
                    message = "Buffered ICE candidate (no remote description yet)",
                    fields = mapOf("peer" to remote, "buffered" to session.pendingIceCandidates.size),
                )
            }
        }
    }

    private suspend fun teardownRemote(remote: PeerId, reason: String, rejected: Boolean = false) {
        val session = removeSession(remote) ?: return
        session.signalMutex.withLock {
            session.dispose()
            if (rejected) {
                emitSessionEvent(WebRtcSessionEvent.Rejected(session.remotePeer, reason))
            } else {
                emitSessionEvent(WebRtcSessionEvent.Closed(session.remotePeer))
            }
        }
        AppLog.info(
            component = LogComponent.WEBRTC_BACKEND,
            event = LogEvent.SESSION_STATE_CHANGED,
            message = "Tore down session",
            fields = mapOf("peer" to remote, "reason" to reason),
        )
    }

    private suspend fun drainPendingIce(session: Session) {
        val pending = session.pendingIceCandidates
        if (pending.isEmpty()) return
        AppLog.debug(
            component = LogComponent.WEBRTC_BACKEND,
            event = LogEvent.SIGNAL_INBOUND_HANDLED,
            message = "Draining buffered ICE candidates",
            fields = mapOf("peer" to session.remotePeer, "count" to pending.size),
        )
        pending.forEach { addIceQuietly(session, it) }
        pending.clear()
    }

    private suspend fun addIceQuietly(session: Session, candidate: WebRtc.IceCandidate) {
        try {
            session.peerConnection.addIceCandidate(candidate)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            AppLog.debug(
                component = LogComponent.WEBRTC_BACKEND,
                event = LogEvent.SIGNAL_INBOUND_HANDLED,
                message = "Ignored an ICE candidate the connection refused",
                fields = mapOf("peer" to session.remotePeer, "error" to e.toString()),
            )
        }
    }

    private suspend fun maybeRenegotiateLocked(session: Session) {
        if (session.disposed.value) return
        if (!session.renegotiationPending.compareAndSet(expect = true, update = false)) return
        val pc = session.peerConnection
        if (pc.signalingState.value != WebRtc.SignalingState.STABLE) {
            session.renegotiationPending.value = true
            return
        }
        val local = requireNotNull(localDevice)
        val offer = try {
            pc.createOffer().also { pc.setLocalDescription(it) }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            failSession(session, "Renegotiation offer failed: ${e.message ?: e}")
            return
        }

        emitSignal(
            WebRtcSignal(
                kind = WebRtcSignalKind.OFFER,
                source = local,
                target = session.remotePeer,
                payload = offer.sdp.encodeToByteArray(),
            )
        )
        AppLog.debug(
            component = LogComponent.WEBRTC_BACKEND,
            event = LogEvent.SIGNAL_OUTBOUND_EMITTED,
            message = "Emitted renegotiation offer",
            fields = mapOf("peer" to session.remotePeer),
        )
    }

    private fun failSession(session: Session, reason: String) =
        endSession(session, WebRtcSessionEvent.Failed(peer = session.remotePeer, reason = reason))

    /** Forgets [session] (unless already replaced), closes it and reports [event]. */
    private fun endSession(session: Session, event: WebRtcSessionEvent) {
        sessions.update { if (it[session.remotePeer] === session) it - session.remotePeer else it }
        session.dispose()
        emitSessionEvent(event)
    }

    /**
     * Ends [session] from one of its own events: a broken connection is never reused, so the link keeper's
     * re-open builds a fresh one. Runs outside the event handler (which must not suspend), under the lock.
     */
    private fun endSessionLater(session: Session, event: WebRtcSessionEvent) {
        scope?.launch {
            session.signalMutex.withLock { if (!session.disposed.value) endSession(session, event) }
        }
    }

    /** New ICE credentials on the next offer: the negotiation-needed it raises renegotiates the session. */
    private fun restartIce(session: Session, reason: String) {
        if (session.disposed.value) return
        AppLog.info(
            component = LogComponent.WEBRTC_BACKEND,
            event = LogEvent.SESSION_STATE_CHANGED,
            message = "Restarting ICE",
            fields = mapOf("peer" to session.remotePeer, "reason" to reason),
        )
        try {
            session.peerConnection.restartIce()
        } catch (e: Exception) {
            // Closed under us: the session's own events end it.
            AppLog.debug(
                component = LogComponent.WEBRTC_BACKEND,
                event = LogEvent.SESSION_STATE_CHANGED,
                message = "ICE restart failed",
                fields = mapOf("peer" to session.remotePeer, "error" to e.toString()),
            )
        }
    }

    private fun removeSession(peer: PeerId): Session? = sessions.getAndUpdate { it - peer }[peer]

    private fun isPolite(local: PeerId, remote: PeerId): Boolean = local.id > remote.id

    /** Builds [peer]'s connection and subscribes to its events; the caller holds [sessionCreation]. */
    private suspend fun createSession(peer: PeerId): Session {
        val local = requireNotNull(localDevice) { "WebRTC backend is not started" }
        val backendScope = requireNotNull(scope) { "WebRTC backend is not started" }
        val currentEngine = requireNotNull(engine) { "WebRTC engine is not available" }
        val iceServers = config.value.iceServers.map { WebRtc.IceServer(it.urls, it.username, it.password) }
        val pc = currentEngine.createPeerConnection {
            this.iceServers = iceServers
            // Event flows emit without suspending: a deep replay buffer keeps a busy collector from losing any.
            dataChannelEventsReplay = EVENT_BUFFER
            iceCandidatesReplay = EVENT_BUFFER
        }
        val sessionScope = CoroutineScope(
            backendScope.coroutineContext + SupervisorJob(backendScope.coroutineContext[Job])
        )
        val session = Session(peer, pc, sessionScope)
        subscribe(local, session)
        sessions.update { it + (peer to session) }
        return session
    }

    /** Collectors for [session]'s connection, subscribed before this returns, so no event is missed. */
    private fun subscribe(local: PeerId, session: Session) {
        val pc = session.peerConnection
        val peer = session.remotePeer
        session.scope.launch(start = CoroutineStart.UNDISPATCHED) {
            pc.iceCandidates.collect { candidate ->
                emitSignal(
                    WebRtcSignal(
                        kind = WebRtcSignalKind.ICE,
                        source = local,
                        target = peer,
                        payload = encodeIceCandidate(candidate),
                    )
                )
            }
        }
        session.scope.launch(start = CoroutineStart.UNDISPATCHED) {
            pc.state.collect { state ->
                when (state) {
                    WebRtc.ConnectionState.CONNECTING -> emitSessionEvent(WebRtcSessionEvent.Connecting(peer))

                    // Deliberately no Connected here: the connection reaching CONNECTED precedes the
                    // envelope channel opening, and Connected means the channel can carry data (see
                    // WebRtcSessionState). The channel's Open event is the single Connected source.
                    WebRtc.ConnectionState.CONNECTED -> session.disconnectGrace?.cancel()

                    // A brief drop often heals by itself; one that lasts gets an ICE restart.
                    WebRtc.ConnectionState.DISCONNECTED -> {
                        session.disconnectGrace?.cancel()
                        session.disconnectGrace = session.scope.launch {
                            delay(config.value.disconnectedGrace)
                            if (pc.state.value == WebRtc.ConnectionState.DISCONNECTED) {
                                restartIce(session, "disconnected for ${config.value.disconnectedGrace}")
                            }
                        }
                    }

                    WebRtc.ConnectionState.FAILED -> endSessionLater(
                        session,
                        WebRtcSessionEvent.Failed(peer = peer, reason = "Peer connection entered FAILED state"),
                    )

                    WebRtc.ConnectionState.CLOSED -> endSessionLater(session, WebRtcSessionEvent.Closed(peer))

                    WebRtc.ConnectionState.NEW -> Unit
                }
            }
        }
        session.scope.launch(start = CoroutineStart.UNDISPATCHED) {
            pc.negotiationNeeded.collect {
                session.renegotiationPending.value = true
                session.signalMutex.withLock { maybeRenegotiateLocked(session) }
            }
        }
        session.scope.launch(start = CoroutineStart.UNDISPATCHED) {
            pc.dataChannelEvents.collect { event -> onDataChannelEvent(session, event) }
        }
    }

    /**
     * One data channel event. Never suspends: the connection emits without waiting. Ktor reports a
     * channel the remote opened only by its Open event, so an Open for a channel we don't hold is an
     * inbound one.
     */
    private fun onDataChannelEvent(session: Session, event: DataChannelEvent) {
        val channel = event.channel
        val label = channel.label
        val isFile = label.startsWith(FILE_CHANNEL_PREFIX)
        when (event) {
            is DataChannelEvent.Open -> when {
                isFile -> {
                    if (session.fileChannel(label) !== channel && !adoptInboundFileChannel(session, channel)) return
                    session.fileChannelOpen(label).complete(Unit)
                    emitFileChannelEvent(WebRtcFileChannelEvent.Active(FileChannelId(session.remotePeer, label)))
                }

                label.startsWith(ENVELOPE_CHANNEL_PREFIX) -> {
                    if (session.envelopeChannel !== channel) {
                        // One of ours, dropped by a rollback while its Open was on the way.
                        if (channel.state != WebRtc.DataChannel.State.OPEN) return
                        if (session.disposed.value) return closeQuietly("envelope channel") { channel.close() }
                        AppLog.debug(
                            component = LogComponent.WEBRTC_BACKEND,
                            event = LogEvent.SESSION_STATE_CHANGED,
                            message = "Attached inbound envelope channel",
                            fields = mapOf("peer" to session.remotePeer, "label" to label),
                        )
                        attachEnvelopeChannel(session, channel)
                    }
                    session.envelopeChannelOpen.complete(Unit)
                    // Align session events with the hasSession contract: Connected means the
                    // envelope channel can carry data, not just that the connection is up.
                    emitSessionEvent(WebRtcSessionEvent.Connected(session.remotePeer))
                }

                else -> {
                    AppLog.warn(
                        component = LogComponent.WEBRTC_BACKEND,
                        event = LogEvent.SESSION_STATE_CHANGED,
                        message = "Closed an inbound data channel of unknown kind",
                        fields = mapOf("peer" to session.remotePeer, "label" to label),
                    )
                    closeQuietly("unknown channel $label") { channel.close() }
                }
            }

            is DataChannelEvent.Closed -> when {
                // The reader drains what the channel received, then closes the inbound side.
                isFile -> session.forgetFileChannel(label, channel)

                // The envelope channel is the session's usability predicate (hasSession reads its
                // state), so losing it ends the session: it surfaces as Closed rather than a stale
                // CONNECTED, and the next open builds a fresh connection. Explicit teardowns stop
                // these collectors before closing, so they cannot double-emit.
                session.envelopeChannel === channel ->
                    endSessionLater(session, WebRtcSessionEvent.Closed(session.remotePeer))
            }

            is DataChannelEvent.BufferedAmountLow -> if (isFile && session.fileChannel(label) === channel) {
                fileInbox?.bufferedAmountChanged(FileChannelId(session.remotePeer, label), channel.bufferedAmount)
            }

            is DataChannelEvent.Closing, is DataChannelEvent.Error -> Unit
        }
    }

    /**
     * Takes over a file channel the remote opened; false when there is nothing to take. Its reliability is
     * not checked: we create every file channel reliable (see [applyKind]), and a peer that opens a lossy one
     * only stalls its own fetch, which the block list and the stall trigger already handle.
     */
    private fun adoptInboundFileChannel(session: Session, channel: WebRtcDataChannel): Boolean {
        // One of ours, closed while its Open was on the way: nothing to adopt.
        if (channel.state != WebRtc.DataChannel.State.OPEN) return false
        AppLog.debug(
            component = LogComponent.WEBRTC_BACKEND,
            event = LogEvent.SESSION_STATE_CHANGED,
            message = "Attached inbound file channel",
            fields = mapOf("peer" to session.remotePeer, "label" to channel.label),
        )
        if (!attachFileChannel(session, channel)) return false
        emitFileChannelEvent(WebRtcFileChannelEvent.Adding(FileChannelId(session.remotePeer, channel.label)))
        return true
    }

    /** Makes [channel] [session]'s envelope channel and starts reading it. */
    private fun attachEnvelopeChannel(session: Session, channel: WebRtcDataChannel) {
        session.setEnvelopeChannel(channel)
        val local = requireNotNull(localDevice)
        session.scope.launch {
            for (message in channel) {
                val bytes = message.binaryOrNull() ?: continue
                incomingDataFlow.emit(
                    WebRtcDataFrame(
                        source = session.remotePeer,
                        target = local,
                        dataType = WebRtcDataType.ENVELOPE_BINARY,
                        payload = bytes,
                    )
                )
            }
        }
    }

    /**
     * Tracks [channel] as one of [session]'s file channels and feeds its messages to the inbox. False
     * (and the channel closed) when the session or the backend is already torn down.
     */
    private fun attachFileChannel(session: Session, channel: WebRtcDataChannel): Boolean {
        val id = FileChannelId(session.remotePeer, channel.label)
        val inbox = fileInbox
        if (inbox == null || !session.putFileChannel(channel)) {
            // Nothing will ever read it.
            closeQuietly("file channel ${channel.label}") { channel.close() }
            return false
        }
        inbox.open(id) { emitFileChannelEvent(WebRtcFileChannelEvent.Removed(id)) }
        session.scope.launch {
            try {
                for (message in channel) {
                    val bytes = message.binaryOrNull() ?: continue
                    if (!inbox.deliver(id, bytes)) {
                        AppLog.debug(
                            component = LogComponent.WEBRTC_BACKEND,
                            event = LogEvent.SESSION_STATE_CHANGED,
                            message = "Dropped a frame on a closed file channel",
                            fields = mapOf("peer" to id.peer, "channelLabel" to id.label),
                        )
                    }
                }
            } finally {
                // The channel closed (or the session went): Removed follows the last queued frame.
                inbox.close(id)
            }
        }
        return true
    }

    /** Stop [id]'s inbound side; Removed follows its last queued frame (or now, if it had none). */
    private fun closeInbound(id: FileChannelId) {
        val inbox = fileInbox
        if (inbox != null && inbox.isOpen(id)) inbox.close(id) else emitFileChannelEvent(
            WebRtcFileChannelEvent.Removed(id)
        )
    }

    private fun envelopeChannelLabel(local: PeerId, target: PeerId): String =
        "$ENVELOPE_CHANNEL_PREFIX${local.id}-${target.id}"

    private suspend fun awaitOpen(opened: CompletableDeferred<Unit>, what: String, peer: PeerId) {
        val timeout = config.value.channelOpenTimeout
        withTimeoutOrNull(timeout) { opened.await() } ?: error("$what did not open within $timeout for $peer")
    }

    private fun requirePayloadFits(payload: ByteArray) {
        val maxPayloadBytes = config.value.maxPayloadBytes
        if (payload.size > maxPayloadBytes) {
            throw TransportException.PayloadTooLarge(sizeBytes = payload.size, limitBytes = maxPayloadBytes)
        }
    }

    private fun emitSignal(signal: WebRtcSignal) {
        AppLog.debug(
            component = LogComponent.WEBRTC_BACKEND,
            event = LogEvent.SIGNAL_OUTBOUND_EMITTED,
            message = "Emitting outbound WebRTC signal",
            fields = mapOf("kind" to signal.kind.name, "target" to signal.target),
        )
        signalQueue.trySend(signal)
    }

    private fun emitSessionEvent(event: WebRtcSessionEvent) {
        when (event) {
            is WebRtcSessionEvent.Failed -> AppLog.warn(
                component = LogComponent.WEBRTC_BACKEND,
                event = LogEvent.SESSION_FAILED,
                message = "WebRTC backend session failed",
                fields = mapOf("peer" to event.peer, "reason" to event.reason),
            )

            else -> AppLog.debug(
                component = LogComponent.WEBRTC_BACKEND,
                event = LogEvent.SESSION_STATE_CHANGED,
                message = "WebRTC backend session event",
                fields = mapOf("type" to event::class.simpleName),
            )
        }
        sessionEventQueue.trySend(event)
    }

    private fun emitFileChannelEvent(event: WebRtcFileChannelEvent) {
        fileEventQueue.trySend(event)
    }

    /**
     * One remote device's connection and its channels. [scope] runs its event collectors and channel
     * readers; [dispose] cancels it before closing anything, so a teardown never reports itself.
     */
    private class Session(
        val remotePeer: PeerId,
        val peerConnection: WebRtcPeerConnection,
        val scope: CoroutineScope,
    ) {
        val signalMutex = Mutex()
        val disposed = MutableStateFlow(false)

        @Volatile
        var envelopeChannel: WebRtcDataChannel? = null
            private set

        // Envelope channels replaced by an inbound one: still open and read, closed with the session.
        private val replacedEnvelopeChannels = MutableStateFlow<List<WebRtcDataChannel>>(emptyList())

        private val fileChannels = MutableStateFlow<Map<String, WebRtcDataChannel>>(emptyMap())
        private val fileChannelOpens = MutableStateFlow<Map<String, CompletableDeferred<Unit>>>(emptyMap())

        @Volatile
        var remoteDescriptionApplied: Boolean = false

        // Guarded by signalMutex.
        val pendingIceCandidates = mutableListOf<WebRtc.IceCandidate>()
        val renegotiationPending = MutableStateFlow(false)

        @Volatile
        var envelopeChannelOpen: CompletableDeferred<Unit> = CompletableDeferred()

        /** The pending ICE restart of a connection that went DISCONNECTED; cancelled when it reconnects. */
        @Volatile
        var disconnectGrace: Job? = null

        fun envelopeIsOpen(): Boolean = envelopeChannel?.state == WebRtc.DataChannel.State.OPEN

        fun setEnvelopeChannel(channel: WebRtcDataChannel) {
            envelopeChannel?.let { old -> replacedEnvelopeChannels.update { it + old } }
            envelopeChannel = channel
        }

        fun disposeEnvelopeChannel() {
            val channel = envelopeChannel ?: return
            envelopeChannel = null
            closeQuietly("envelope channel") { channel.close() }
        }

        fun fileChannel(label: String): WebRtcDataChannel? = fileChannels.value[label]

        fun fileChannelOpen(label: String): CompletableDeferred<Unit> {
            val fresh = CompletableDeferred<Unit>()
            return fileChannelOpens.updateAndGet { if (label in it) it else it + (label to fresh) }[label] ?: fresh
        }

        /** False once the session is disposed: a channel attached after that is never tracked. */
        fun putFileChannel(channel: WebRtcDataChannel): Boolean {
            if (disposed.value) return false
            fileChannels.update { it + (channel.label to channel) }
            fileChannelOpen(channel.label)
            // A dispose that raced the put has already swept the map: sweep this one too.
            if (disposed.value) {
                takeFileChannel(channel.label)?.let { closeQuietly("file channel ${it.label}") { it.close() } }
                return false
            }
            return true
        }

        fun takeFileChannel(label: String): WebRtcDataChannel? {
            fileChannelOpens.update { it - label }
            return fileChannels.getAndUpdate { it - label }[label]
        }

        /** Drops [label] if it is still [channel] (a reopened label keeps its new channel). */
        fun forgetFileChannel(label: String, channel: WebRtcDataChannel) {
            if (fileChannels.value[label] === channel) takeFileChannel(label)
        }

        /** Closes everything; the channel readers close their inbound sides as they stop. */
        fun dispose() {
            if (!disposed.compareAndSet(expect = false, update = true)) return
            scope.cancel()
            disposeEnvelopeChannel()
            for (channel in replacedEnvelopeChannels.getAndUpdate { emptyList() }) {
                closeQuietly("envelope channel") { channel.close() }
            }
            for ((label, channel) in fileChannels.getAndUpdate { emptyMap() }) {
                closeQuietly("file channel $label") { channel.close() }
            }
            fileChannelOpens.value = emptyMap()
            closeQuietly("peer connection") { peerConnection.close() }
        }

        suspend fun drainEnvelopeChannel(timeout: Duration) {
            val channel = envelopeChannel ?: return
            withTimeoutOrNull(timeout) {
                while (channel.bufferedAmount > 0) delay(10.milliseconds)
            }
        }
    }

    private companion object {
        const val ENVELOPE_CHANNEL_PREFIX = "yapyap-env-"

        /** Replay depth for the connection's data channel and ICE candidate events. */
        const val EVENT_BUFFER = 256
    }
}

/**
 * Closes a channel, connection or engine during teardown. It may already be closed by the remote or by
 * the native side, so a failure here is logged and the teardown goes on with the next object.
 */
private inline fun closeQuietly(what: String, close: () -> Unit) {
    try {
        close()
    } catch (e: Exception) {
        AppLog.debug(
            component = LogComponent.WEBRTC_BACKEND,
            event = LogEvent.SESSION_STATE_CHANGED,
            message = "Close failed during teardown",
            fields = mapOf("what" to what, "error" to e.toString()),
        )
    }
}

/**
 * Channel parameters per kind. File channels are always reliable (ordered, no retransmit or lifetime
 * limit) whatever [config] says; the envelope channel follows [config]. Messages a channel receives
 * wait in an unbounded buffer, never dropped: the file fetch's credit window bounds what a peer sends.
 */
internal fun WebRtcDataChannelOptions.applyKind(config: WebRtcBackendConfig, dataType: WebRtcDataType) {
    when (dataType) {
        WebRtcDataType.FILE_DATA -> ordered = true

        WebRtcDataType.ENVELOPE_BINARY -> {
            ordered = config.orderedDataChannel
            maxRetransmits = config.maxRetransmits
            maxPacketLifeTime = config.maxPacketLifeTimeMs?.milliseconds
        }
    }
    receiveOptions = { capacity = Channel.UNLIMITED }
}

/** ICE candidate wire form inside a SIGNAL: `u16 midLength, mid, i32 mLineIndex, i32 sdpLength, sdp`. */
internal fun encodeIceCandidate(candidate: WebRtc.IceCandidate): ByteArray {
    val mid = candidate.sdpMid.encodeToByteArray()
    val sdp = candidate.candidate.encodeToByteArray()
    val writer = ByteWriter(2 + mid.size + 4 + 4 + sdp.size)
    writer.writeShort(mid.size)
    writer.writeBytes(mid)
    writer.writeInt(candidate.sdpMLineIndex)
    writer.writeInt(sdp.size)
    writer.writeBytes(sdp)
    return writer.toByteArray()
}

/** Null for a malformed candidate (it is dropped, as a refused one would be). */
internal fun decodeIceCandidate(bytes: ByteArray): WebRtc.IceCandidate? =
    try {
        val reader = ByteReader(bytes)
        val mid = reader.readBytes(reader.readShort()).decodeToString()
        val mLineIndex = reader.readInt()
        val sdpLength = reader.readInt()
        require(sdpLength >= 0) { "negative sdp length" }
        val sdp = reader.readBytes(sdpLength).decodeToString()
        reader.requireFullyRead()
        WebRtc.IceCandidate(candidate = sdp, sdpMid = mid, sdpMLineIndex = mLineIndex)
    } catch (e: Exception) {
        null
    }
