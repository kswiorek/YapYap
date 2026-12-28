package org.yapyap.transport.webrtc.backend

import io.ktor.client.webrtc.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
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
import org.yapyap.logging.LogLevel
import org.yapyap.logging.guarded
import org.yapyap.protocol.LocalSourceId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RemoteStreamId
import org.yapyap.protocol.envelopes.WebRtcSessionId
import org.yapyap.protocol.envelopes.WebRtcSignal
import org.yapyap.protocol.envelopes.WebRtcSignalKind
import org.yapyap.transport.TransportException
import org.yapyap.transport.network.NetworkChange
import org.yapyap.transport.network.NetworkMonitor
import org.yapyap.transport.webrtc.port.IceServerSource
import org.yapyap.transport.webrtc.port.MediaTracks
import org.yapyap.transport.webrtc.stats.WebRtcStatsParser
import org.yapyap.transport.webrtc.types.FILE_CHANNEL_PREFIX
import org.yapyap.transport.webrtc.types.FileChannelId
import org.yapyap.transport.webrtc.types.OutgoingWebRtcSignal
import org.yapyap.transport.webrtc.types.SenderEncoding
import org.yapyap.transport.webrtc.types.WebRtcConnectionStats
import org.yapyap.transport.webrtc.types.WebRtcEnvelopeFrame
import org.yapyap.transport.webrtc.types.WebRtcFileChannelEvent
import org.yapyap.transport.webrtc.types.WebRtcFileFrame
import org.yapyap.transport.webrtc.types.WebRtcMediaKind
import org.yapyap.transport.webrtc.types.WebRtcReachability
import org.yapyap.transport.webrtc.types.WebRtcRemoteStreamEvent
import org.yapyap.transport.webrtc.types.WebRtcSessionEvent
import kotlin.concurrent.Volatile
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlin.uuid.Uuid

/**
 * The WebRTC backend, common to every platform, on the Ktor WebRTC client. One peer connection per remote
 * device carries the envelope channel and the per-fetch file channels; perfect negotiation (the device with
 * the larger id is polite) settles glare. Ktor types stay inside this class.
 *
 * The [engine] is borrowed: the node's media service owns it for the node's lifetime (it shares its native
 * factory with local media tracks), so the backend never builds or closes it; [stop] closes only the
 * backend's own connections.
 *
 * Media (docs/modules/av/design.md §7.3, §8.1): tracks ride the same connection. Local tracks come from [mediaTracks]
 * by id and are sent with [attachTrack]; every track a peer sends is handed to [mediaTracks] and reported upward
 * by id only ([remoteStreamEvents]), and ended there before its connection is freed.
 *
 * Session repair: a connection that fails or closes, or loses its envelope channel, is torn down and
 * forgotten, so the next [openSession] builds a fresh one; so is one whose offer has no answer within
 * [WebRtcBackendConfig.answerTimeout]. A connection that stays disconnected for
 * [WebRtcBackendConfig.disconnectedGrace], and every live one when [networkMonitor] reports a new network
 * (online again, switched, woke from sleep), gets an ICE restart instead: the renegotiation keeps its
 * channels, so file fetches survive a network change.
 *
 * Session ids (docs/modules/webrtc-health.md §1): every signal names the session it is from and the one it is meant for,
 * so a peer that restarted cannot answer an old session's renegotiation as a new one. An offer for a session we
 * don't have, or one we cannot apply, is refused, and a refusal fails the offerer's session; a first offer from a
 * newer session of the peer's replaces ours; other signals for a session we don't have are dropped.
 *
 * Reachability: a probe ([probeReachability]) classifies the local network on start, on every network
 * change and every [WebRtcBackendConfig.reachabilityProbeInterval]; [reachability] holds the latest result.
 *
 * Native objects: a Ktor channel or connection reads its native object on every getter, and closing one
 * frees that object, so nothing may touch it after. Hence: every native call on a session's channels and
 * connection runs under its [Session.signalMutex] (sends included); a channel closed while the session
 * lives is only shut ([Session.retire]) and freed under the lock once its Closed event arrived; the event
 * handler reads only what [Session] cached (label, open); and a session is freed only after its collectors
 * have stopped ([Session.dispose]).
 */
internal class DefaultWebRtcBackend(
    private val config: StateFlow<WebRtcBackendConfig>,
    private val engine: WebRtcEngine,
    private val networkMonitor: NetworkMonitor?,
    private val mediaTracks: MediaTracks,
    private val iceServerSource: IceServerSource,
) : WebRtcBackend {

    private val outgoingSignalFlow = MutableSharedFlow<OutgoingWebRtcSignal>(extraBufferCapacity = 64)
    private val incomingDataFlow = MutableSharedFlow<WebRtcEnvelopeFrame>(extraBufferCapacity = 256)
    private val incomingFileFlow = MutableSharedFlow<WebRtcFileFrame>(extraBufferCapacity = 256)
    private val sessionEventFlow = MutableSharedFlow<WebRtcSessionEvent>(extraBufferCapacity = 64)
    private val fileChannelEventFlow = MutableSharedFlow<WebRtcFileChannelEvent>(extraBufferCapacity = 256)
    private val remoteStreamEventFlow = MutableSharedFlow<WebRtcRemoteStreamEvent>(extraBufferCapacity = 64)

    override val outgoingSignals: Flow<OutgoingWebRtcSignal> = outgoingSignalFlow.asSharedFlow()
    override val incomingEnvelopeFrames: Flow<WebRtcEnvelopeFrame> = incomingDataFlow.asSharedFlow()
    override val incomingFileFrames: Flow<WebRtcFileFrame> = incomingFileFlow.asSharedFlow()
    override val sessionEvents: Flow<WebRtcSessionEvent> = sessionEventFlow.asSharedFlow()
    override val fileChannelEvents: Flow<WebRtcFileChannelEvent> = fileChannelEventFlow.asSharedFlow()
    override val remoteStreamEvents: Flow<WebRtcRemoteStreamEvent> = remoteStreamEventFlow.asSharedFlow()

    private val reachabilityFlow = MutableStateFlow<WebRtcReachability?>(null)
    override val reachability: StateFlow<WebRtcReachability?> = reachabilityFlow.asStateFlow()

    // Probe requests: start, network changes, the interval. Conflated: one probe covers any number of them.
    private val probeRequests = Channel<Unit>(Channel.CONFLATED)

    @Volatile
    private var localDevice: PeerId? = null

    @Volatile
    private var scope: CoroutineScope? = null

    @Volatile
    private var fileInbox: FileChannelInbox? = null

    // Copy-on-write: few peers, and hasSession reads it from any thread without a lock.
    private val sessions = MutableStateFlow<Map<PeerId, Session>>(emptyMap())

    // Session creation suspends (the engine builds the connection), so get-or-create is serialized.
    private val sessionCreation = Mutex()

    // ICE candidates sent with a peer session's first offer that no session of ours has paired with yet: they
    // overtook the offer (another Tor stream, a reordered delivery), or came in a glare or from the peer's new
    // session. Kept by that session's id for earlyIceWindow, at most earlyIceMaxPerPeer per peer, for the session
    // that pairs with it; no other takes them.
    private val earlyIce = MutableStateFlow<Map<PeerId, List<EarlyIceCandidate>>>(emptyMap())

    private class EarlyIceCandidate(
        val candidate: WebRtc.IceCandidate,
        val session: WebRtcSessionId,
        val received: TimeMark,
    )

    // False from stop() on: no new session is created (guarded by sessionCreation).
    @Volatile
    private var accepting = false

    // Ordered delivery: event handlers only trySend into a queue drained by one coroutine.
    // Each data channel's own receive buffer orders its messages; file channels feed the
    // [FileChannelInbox], so a stalled file consumer never delays envelopes.
    private val signalQueue = Channel<OutgoingWebRtcSignal>(Channel.UNLIMITED)
    private val sessionEventQueue = Channel<WebRtcSessionEvent>(Channel.UNLIMITED)
    private val fileEventQueue = Channel<WebRtcFileChannelEvent>(Channel.UNLIMITED)
    private val remoteStreamQueue = Channel<WebRtcRemoteStreamEvent>(Channel.UNLIMITED)

    override suspend fun start(localDevice: PeerId) {
        check(this.localDevice == null) { "WebRTC backend is already started" }
        this.localDevice = localDevice
        accepting = true
        val startedScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        this.scope = startedScope
        this.fileInbox = FileChannelInbox(startedScope, config) { frame -> incomingFileFlow.emit(frame) }
        networkMonitor?.let { monitor ->
            startedScope.launch {
                // The current state is the baseline; each new generation is a network change.
                monitor.state.drop(1).distinctUntilChangedBy { it.generation }.collect { state ->
                    probeRequests.trySend(Unit)
                    // Offline: nothing to restart over; the connections fail or recover on their own.
                    if (state.change == NetworkChange.OFFLINE) return@collect
                    sessions.value.values.forEach { restartIce(it, "network ${state.change}") }
                }
            }
        }
        startedScope.launch {
            while (true) {
                probeRequests.trySend(Unit)
                delay(config.value.reachabilityProbeInterval)
            }
        }
        startedScope.launch {
            while (true) {
                probeRequests.receive()
                probeOnce()
            }
        }
        startedScope.launch {
            mediaTracks.encodingChanges.collect {
                val videos = sentVideos()
                shareBudget(videos, senders = videos.size, lifted = true)
            }
        }
        startedScope.launch {
            // The current one is in every description from the start.
            mediaTracks.voiceLimit.drop(1).collect { renegotiateVoices() }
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
        startedScope.launch {
            for (event in remoteStreamQueue) remoteStreamEventFlow.emit(event)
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
        // Under the creation lock: no session created while we stop can outlive it in the map.
        val live = sessionCreation.withLock {
            accepting = false
            sessions.getAndUpdate { emptyMap() }.values
        }

        // Drain envelope channels so buffered LogOff/outbound data hits the wire first.
        live.forEach { it.drainEnvelopeChannel(drainTimeout) }
        live.forEach { session -> session.signalMutex.withLock { session.dispose() } }
        // Disposing ended the sessions' received streams: hand those ends over before the drainers go, so whoever
        // took the streams in lets them go.
        while (true) remoteStreamEventFlow.emit(remoteStreamQueue.tryReceive().getOrNull() ?: break)
        // A stop while backpressured releases the holders waiting in awaitBufferedBelow.
        fileInbox?.closeAll()
        fileInbox = null
        // Join the drainers first: their last events must not outlive the purge below.
        scope?.coroutineContext?.get(Job)?.cancelAndJoin()
        // Drop stale events so a restart does not replay pre-stop signals or channel events.
        signalQueue.discardQueued()
        sessionEventQueue.discardQueued()
        fileEventQueue.discardQueued()
        remoteStreamQueue.discardQueued()
        scope = null
        probeRequests.discardQueued()
        earlyIce.value = emptyMap()
        reachabilityFlow.value = null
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
            createSession(target, peerSession = null)
        }

        session.signalMutex.withLock {
            if (session.disposed.value) return
            val label = envelopeChannelLabel(local, target)
            val channel = session.peerConnection.createDataChannel(label) { reliableChannel() }
            // Its Open may already have been handled as an inbound channel's.
            if (session.lookup(channel) == null) {
                val tracked = session.track(channel, label)
                attachEnvelopeChannel(session, tracked)
                if (openedAtCreation(tracked)) onEnvelopeOpen(session)
            }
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
            fields = mapOf(
                "kind" to signal.kind.name,
                "source" to signal.source,
                "sourceSession" to signal.sourceSession,
                "targetSession" to signal.targetSession,
            ),
        )
        when (signal.kind) {
            WebRtcSignalKind.OFFER -> handleRemoteOffer(local, signal)
            WebRtcSignalKind.ANSWER -> handleRemoteAnswer(signal)
            WebRtcSignalKind.ICE -> handleRemoteIce(signal)
            WebRtcSignalKind.REFUSAL -> handleRemoteRefusal(signal)
        }
    }

    private suspend fun createConnection(servers: List<WebRtcIceServerConfig>): WebRtcPeerConnection =
        engine.createPeerConnection {
            iceServers = iceServers(servers)
            // Event flows emit without suspending: a deep replay buffer keeps a busy collector from losing any.
            dataChannelEventsReplay = config.value.eventReplayDepth
            iceCandidatesReplay = config.value.eventReplayDepth
        }

    private fun iceServers(servers: List<WebRtcIceServerConfig>): List<WebRtc.IceServer> =
        servers.map { WebRtc.IceServer(it.urls, it.username, it.password) }

    private suspend fun probeOnce() {
        val current = config.value
        val result = try {
            probeReachability(
                engine,
                iceServers(config.value.iceServers),
                current.reachabilityProbeTimeout,
                candidateReplay = current.eventReplayDepth,
            )
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            AppLog.warn(
                component = LogComponent.WEBRTC_BACKEND,
                event = LogEvent.REACHABILITY_PROBED,
                message = "WebRTC reachability probe failed",
                fields = mapOf("error" to e.toString()),
            )
            return
        }
        if (result != reachabilityFlow.value) {
            AppLog.info(
                component = LogComponent.WEBRTC_BACKEND,
                event = LogEvent.REACHABILITY_PROBED,
                message = "WebRTC reachability",
                fields = mapOf(
                    "host" to result.host,
                    "reflexive" to result.reflexive,
                    "symmetricNat" to result.symmetricNat,
                    "relay" to result.relay,
                ),
            )
        }
        reachabilityFlow.value = result
    }

    override fun hasSession(target: PeerId): Boolean = sessions.value[target]?.envelopeIsOpen() == true

    override fun isInDoubt(target: PeerId): Boolean =
        sessions.value[target]?.let { it.envelopeIsOpen() && !it.isConnected() } == true

    override fun isCurrent(signal: WebRtcSignal): Boolean =
        signal.kind == WebRtcSignalKind.REFUSAL ||
            sessions.value[signal.target]?.let { it.localId == signal.sourceSession && !it.disposed.value } == true

    override suspend fun closeSession(target: PeerId) {
        check(localDevice != null) { "WebRTC backend must be started before closing session" }
        val session = removeSession(target) ?: return
        session.signalMutex.withLock {
            session.dispose()
            emitSessionEvent(WebRtcSessionEvent.Closed(session.remotePeer))
        }
    }

    override suspend fun sendEnvelope(target: PeerId, payload: ByteArray) {
        check(localDevice != null) { "WebRTC backend must be started before sending data" }
        val session = sessions.value[target] ?: error("Unknown session for target: $target")
        requirePayloadFits(payload)

        if (!session.envelopeIsOpen()) awaitOpen(session.envelopeChannelOpen, "Channel", session.remotePeer)
        session.signalMutex.withLock {
            check(!session.disposed.value) { "WebRTC session to $target closed" }
            val channel = session.envelope?.takeIf { it.open }
                ?: error("Data channel is not open for target: $target")
            channel.rtc.send(payload)
        }
        AppLog.debug(
            component = LogComponent.WEBRTC_BACKEND,
            event = LogEvent.SIGNAL_OUTBOUND_EMITTED,
            message = "Sent WebRTC data frame",
            fields = mapOf(
                "target" to target,
                "payloadSize" to payload.size,
            ),
        )
    }

    override suspend fun openFileChannel(target: PeerId): FileChannelId {
        check(localDevice != null) { "WebRTC backend must be started before opening file channel" }
        val session = sessions.value[target] ?: error("Unknown target: $target")
        val id = FileChannelId(target, "$FILE_CHANNEL_PREFIX${Uuid.random()}")
        session.signalMutex.withLock {
            if (session.disposed.value) error("Session disposed for target: $target")
            val channel = session.peerConnection.createDataChannel(id.label) { reliableChannel() }
            // Its Open may already have been handled as an inbound channel's (attached, Adding and Active sent).
            if (session.lookup(channel) == null) {
                val tracked = session.track(channel, id.label)
                attachFileChannel(session, tracked)
                emitFileChannelEvent(WebRtcFileChannelEvent.Adding(id))
                if (openedAtCreation(tracked)) onFileChannelOpen(session, tracked)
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
                session.fileChannel(channel.label)?.let { session.retire(it) }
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
        if (session.fileChannel(channel.label)?.open != true) {
            awaitOpen(session.fileChannelOpen(channel.label), "File channel ${channel.label}", session.remotePeer)
        }
        session.signalMutex.withLock {
            check(!session.disposed.value) { "WebRTC session to ${channel.peer} closed" }
            val open = session.fileChannel(channel.label)?.takeIf { it.open }
                ?: error("File data channel ${channel.label} is not open for target: ${channel.peer}")
            open.rtc.send(payload)
        }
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
        // The low-threshold event fires when the amount crosses this threshold (a plain field, no native call).
        session.fileChannel(channel.label)?.rtc?.setBufferedAmountLowThreshold(thresholdBytes)
        fileInbox?.awaitBufferedBelow(channel, thresholdBytes) {
            // Under the session lock: a channel is retired or freed only under it.
            session.signalMutex.withLock {
                if (session.disposed.value) null else session.fileChannel(channel.label)?.rtc?.bufferedAmount
            }
        }
    }

    override suspend fun attachTrack(target: PeerId, source: LocalSourceId) {
        check(localDevice != null) { "WebRTC backend must be started before attaching a track" }
        val session = sessions.value[target] ?: error("Unknown session for target: $target")
        val encoding = mediaTracks.encoding(source)
        val role = mediaTracks.local(source)?.id
        // Read before the session's lock: other sessions' locks are taken one at a time, never under this one.
        val others = if (encoding == null) emptyList() else sentVideos().filter { it.session !== session || it.role != role }
        session.signalMutex.withLock {
            check(!session.disposed.value) { "WebRTC session to $target closed" }
            val track = mediaTracks.local(source) ?: error("Local source $source is closed")
            // One sender per track id (the role, §13.1): a new source of the same role takes the existing sender
            // over. libwebrtc names a second sender of one id at random, which would hide the role from the peer.
            // A first sender gets a transceiver of its own: addTrack may reuse one libwebrtc created answering the
            // peer's offer, whose sender keeps its random id and would hide the role just the same.
            val existing = session.senders[track.id]
            val sender = existing
                ?: (addTrackOnOwnTransceiver(session.peerConnection, track) ?: session.peerConnection.addTrack(track))
                    .also { session.senders[track.id] = it }
            if (existing != null) sender.replaceTrack(track)
            session.sending[source] = track.id
            session.sending.entries.removeAll { (other, id) -> id == track.id && other != source }
            // Before negotiation when the sender is new: the codec preferences must be in the first offer.
            if (encoding != null) {
                tuneSenderSafely(
                    session,
                    sender,
                    encoding,
                    bitrateShare(encoding, others.size + 1, config.value.minBudgetShareBps),
                    preferCodecs = existing == null,
                )
            }
        }
        mediaTracks.attached(source)
        shareBudget(others, senders = others.size + 1)
        AppLog.debug(
            component = LogComponent.WEBRTC_BACKEND,
            event = LogEvent.SESSION_STATE_CHANGED,
            message = "Attached local track",
            fields = mapOf("peer" to target, "source" to source.value),
        )
    }

    override suspend fun stats(peer: PeerId): WebRtcConnectionStats? {
        val session = sessions.value[peer] ?: return null
        // Under the session lock, as dispose runs: the connection is never closed while it reports.
        val report = session.signalMutex.withLock {
            if (session.disposed.value) null else session.peerConnection.getStatistics()
        } ?: return null
        val parsed = WebRtcStatsParser.parse(report)
        val streams = session.remoteStreams.value
        return parsed.copy(inbound = parsed.inbound.map { it.copy(stream = it.trackId?.let(streams::get)) })
    }

    override suspend fun detachTrack(target: PeerId, source: LocalSourceId) {
        val session = sessions.value[target] ?: return
        session.signalMutex.withLock {
            if (session.disposed.value) return
            // A source another one already replaced sends nothing here to pause.
            val id = session.sending.remove(source) ?: return
            session.senders[id]?.replaceTrack(null)
        }
        // By the encodings of what is still sent: a source closed before its senders let go has none any more.
        val left = sentVideos()
        shareBudget(left, senders = left.size)
    }

    /** A video [session] sends now, by its [role]: its source goes by another id to a viewer who takes less (§9). */
    private class SentVideo(val session: Session, val role: String)

    /** Every video being sent, each session read under its own lock, never two at once. */
    private suspend fun sentVideos(): List<SentVideo> = sessions.value.values.flatMap { session ->
        session.signalMutex.withLock {
            if (session.disposed.value) return@withLock emptyList()
            session.sending.filterKeys { mediaTracks.encoding(it) != null }.values.map { SentVideo(session, it) }
        }
    }

    /**
     * Re-tunes [videos] to their share of the upload budget between [senders] (docs/modules/av/design.md §9), one session's
     * lock at a time; without a budget they keep the bitrate they have, unless one was just [lifted].
     */
    private suspend fun shareBudget(videos: List<SentVideo>, senders: Int, lifted: Boolean = false) {
        for (video in videos) {
            val session = video.session
            session.signalMutex.withLock {
                if (session.disposed.value) return@withLock
                val source = session.sending.entries.firstOrNull { it.value == video.role }?.key ?: return@withLock
                val sender = session.senders[video.role] ?: return@withLock
                val encoding = mediaTracks.encoding(source)?.takeIf { lifted || it.budgetBps != null } ?: return@withLock
                val bitrate = bitrateShare(encoding, senders, config.value.minBudgetShareBps)
                tuneSenderSafely(session, sender, encoding, bitrate, preferCodecs = false)
            }
        }
    }

    /** Applies [encoding] to [sender]; a failure is logged, never thrown, so the attach or re-split still lands. */
    private fun tuneSenderSafely(
        session: Session,
        sender: WebRtc.RtpSender,
        encoding: SenderEncoding,
        bitrate: Int,
        preferCodecs: Boolean,
    ) {
        try {
            tuneSender(engine, session.peerConnection, sender, encoding, bitrate, preferCodecs)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            AppLog.warn(
                component = LogComponent.WEBRTC_BACKEND,
                event = LogEvent.CALL_MEDIA_FAILED,
                message = "Could not tune a video sender",
                fields = mapOf("peer" to session.remotePeer, "error" to e.toString()),
            )
        }
    }

    private suspend fun handleRemoteOffer(local: PeerId, signal: WebRtcSignal) {
        val remote = signal.source
        val polite = isPolite(local, remote)
        val session = sessionCreation.withLock { sessionForOffer(signal) } ?: return

        val handled = session.signalMutex.withLock {
            // Ended while this waited for its lock: the offer goes to whatever session the peer has now.
            if (session.disposed.value) return@withLock false
            val pc = session.peerConnection
            val offerSdp = signal.payload.decodeToString()
            // Signals take two paths (Tor and the session's own channel), so they can arrive out of order: an
            // offer the remote already rolled back (polite side of a glare) may come after the exchange that
            // replaced it. Applying it would fail the session; it is stale, nobody waits for its answer.
            if (isStaleOffer(pc.remoteDescription, offerSdp)) {
                AppLog.info(
                    component = LogComponent.WEBRTC_BACKEND,
                    event = LogEvent.SESSION_STATE_CHANGED,
                    message = "Ignoring a stale offer",
                    fields = mapOf("peer" to remote),
                )
                return@withLock true
            }
            val state = pc.signalingState.value
            val rolledBack = state == WebRtc.SignalingState.HAVE_LOCAL_OFFER

            if (rolledBack) {
                if (!polite) {
                    AppLog.info(
                        component = LogComponent.WEBRTC_BACKEND,
                        event = LogEvent.SESSION_STATE_CHANGED,
                        message = "Glare: impolite, ignoring inbound offer and sending ours again",
                        fields = mapOf("peer" to remote, "local" to local, "state" to state.name),
                    )
                    // Ours may have been lost on the way: the polite side settles the glare on it, and ignores a
                    // copy of one it has already applied as stale.
                    pc.localDescription?.let { emitDescription(session, WebRtcSignalKind.OFFER, it) }
                    return@withLock true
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
                    refuse(signal, session.localId, "the rollback failed")
                    failSession(session, "Rollback failed: ${e.message ?: e}")
                    return@withLock true
                }
                // The rolled-back offer will never be answered; the one sent after the answer gets its own watch.
                session.stopAnswerWatch()
                // An envelope channel still negotiating goes with the rolled-back offer: the
                // remote's own channel arrives with its offer. An open one carries the session
                // and survives renegotiation.
                if (!session.envelopeIsOpen()) session.envelope?.let { session.retire(it) }
            }
            pair(session, signal.sourceSession)

            // A renegotiation of a live session keeps it CONNECTED: only a session whose envelope
            // channel is not open yet is (still) connecting.
            if (!session.envelopeIsOpen()) emitSessionEvent(WebRtcSessionEvent.Connecting(remote))

            val offer = WebRtc.SessionDescription(
                WebRtc.SessionDescriptionType.OFFER,
                withMicrophoneTuned(offerSdp, sender = pc.localDescription?.sdp, mediaTracks.voiceLimit.value),
            )
            if (isIceRestart(pc.remoteDescription, offer)) session.iceRestarting = true
            val answer = try {
                session.remoteSdp = offerSdp
                pc.setRemoteDescription(offer)
                session.remoteDescriptionApplied = true
                drainPendingIce(session)
                pc.createAnswer().also { pc.setLocalDescription(it) }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                // The offerer starts afresh too, instead of waiting out its answer watch.
                refuse(signal, session.localId, "it could not be applied")
                failSession(session, "Failed to answer remote offer: ${e.message ?: e}")
                return@withLock true
            }

            emitDescription(session, WebRtcSignalKind.ANSWER, answer)
            // A rolled-back offer took what it negotiated with it (a track added meanwhile, say), and its
            // negotiation-needed was spent on it: offer again now that the session is stable.
            if (rolledBack) session.renegotiationPending.value = true
            maybeRenegotiateLocked(session)
            true
        }
        if (!handled) handleRemoteOffer(local, signal)
    }

    /**
     * The session [offer] is for (docs/modules/webrtc-health.md §1, signals name their session): ours it names; a new
     * one for a first offer when we have none, or when ours is paired with an older session of the peer's (the
     * peer restarted, or its old session ended unseen), which is ended for it; ours unpaired in a glare of first
     * offers. Null when the offer is refused (it names a session we don't have) or ignored (a first offer from a
     * session older than the paired one: a late signal). Under [sessionCreation].
     */
    private suspend fun sessionForOffer(offer: WebRtcSignal): Session? {
        val remote = offer.source
        val current = sessions.value[remote]
        val named = offer.targetSession
        if (named != null) {
            if (current != null && current.owns(offer)) return current
            refuse(offer, named, "it names a session we don't have")
            return null
        }
        val paired = current?.remoteId
        return when {
            current == null -> createSession(remote, offer.sourceSession).also {
                AppLog.debug(
                    component = LogComponent.WEBRTC_BACKEND,
                    event = LogEvent.SESSION_STATE_CHANGED,
                    message = "Accepting inbound offer as answerer",
                    fields = mapOf("peer" to remote, "session" to it.localId, "peerSession" to offer.sourceSession),
                )
            }

            // Our first offer and theirs crossed (perfect negotiation settles it), or their first one came again.
            paired == null || paired == offer.sourceSession -> current

            offer.sourceSession < paired -> {
                AppLog.info(
                    component = LogComponent.WEBRTC_BACKEND,
                    event = LogEvent.SESSION_STATE_CHANGED,
                    message = "Ignoring a first offer from a session older than the paired one",
                    fields = mapOf("peer" to remote, "peerSession" to offer.sourceSession, "paired" to paired),
                )
                null
            }

            else -> {
                AppLog.info(
                    component = LogComponent.WEBRTC_BACKEND,
                    event = LogEvent.SESSION_STATE_CHANGED,
                    message = "The peer started a new session; ending ours for it",
                    fields = mapOf("peer" to remote, "peerSession" to offer.sourceSession, "paired" to paired),
                )
                current.signalMutex.withLock {
                    if (!current.disposed.value) {
                        endSession(current, WebRtcSessionEvent.Failed(remote, "The peer started a new session"))
                    }
                }
                createSession(remote, offer.sourceSession)
            }
        }
    }

    /**
     * Answers [offer] with a refusal from our session [ours] (the one it named, or the one that could not apply
     * it), so that its sender fails the session and opens afresh. Over Tor: the session it concerns is gone or
     * going.
     */
    private fun refuse(offer: WebRtcSignal, ours: WebRtcSessionId, why: String) {
        val local = localDevice ?: return
        AppLog.info(
            component = LogComponent.WEBRTC_BACKEND,
            event = LogEvent.SESSION_STATE_CHANGED,
            message = "Refusing an offer",
            fields = mapOf(
                "peer" to offer.source,
                "reason" to why,
                "peerSession" to offer.sourceSession,
                "named" to offer.targetSession,
            ),
        )
        val refusal = WebRtcSignal(
            kind = WebRtcSignalKind.REFUSAL,
            source = local,
            target = offer.source,
            sourceSession = ours,
            targetSession = offer.sourceSession,
            payload = ByteArray(0),
        )
        signalQueue.trySend(OutgoingWebRtcSignal(refusal, overSession = false))
    }

    /** The peer refused our offer: the session it names is failed, so that the next open starts afresh. */
    private suspend fun handleRemoteRefusal(signal: WebRtcSignal) {
        val session = sessions.value[signal.source] ?: return
        session.signalMutex.withLock {
            if (session.disposed.value || !session.owns(signal)) {
                AppLog.debug(
                    component = LogComponent.WEBRTC_BACKEND,
                    event = LogEvent.SIGNAL_INBOUND_HANDLED,
                    message = "Ignoring a refusal for another session",
                    fields = mapOf("peer" to signal.source, "targetSession" to signal.targetSession),
                )
                return@withLock
            }
            failSession(session, "Offer refused by the peer")
        }
    }

    /**
     * Pairs [session] with the peer's session [peerSession], the first time it applies an SDP from it, and takes
     * the candidates that came ahead for that session. Under its lock (or before the session is shared).
     */
    private fun pair(session: Session, peerSession: WebRtcSessionId) {
        if (session.remoteId != null) return
        session.remoteId = peerSession
        session.pendingIceCandidates += takeEarlyIce(session.remotePeer, peerSession)
    }

    private suspend fun handleRemoteAnswer(signal: WebRtcSignal) {
        val remote = signal.source
        val session = sessions.value[remote] ?: return
        session.signalMutex.withLock {
            if (session.disposed.value) return@withLock
            if (!session.owns(signal)) {
                AppLog.debug(
                    component = LogComponent.WEBRTC_BACKEND,
                    event = LogEvent.SIGNAL_INBOUND_HANDLED,
                    message = "Ignoring an answer for another session",
                    fields = mapOf("peer" to remote, "targetSession" to signal.targetSession),
                )
                return@withLock
            }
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
            val answerSdp = signal.payload.decodeToString()
            // A late answer to a local offer rolled back in glare names the same session: its m-lines are the
            // rolled-back offer's and applying it to the replacement offer fails the session.
            val localOffer = session.peerConnection.localDescription?.sdp
            if (!answerMatchesOffer(localOffer, answerSdp)) {
                AppLog.info(
                    component = LogComponent.WEBRTC_BACKEND,
                    event = LogEvent.SESSION_STATE_CHANGED,
                    message = "Ignoring a stale answer",
                    fields = mapOf("peer" to remote),
                )
                return@withLock
            }
            try {
                session.remoteSdp = answerSdp
                val answer = withMicrophoneTuned(answerSdp, sender = localOffer, mediaTracks.voiceLimit.value)
                session.peerConnection.setRemoteDescription(
                    WebRtc.SessionDescription(WebRtc.SessionDescriptionType.ANSWER, answer),
                )
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                failSession(session, "Failed to set remote answer: ${e.message ?: e}")
                return@withLock
            }
            session.stopAnswerWatch()
            pair(session, signal.sourceSession)
            session.remoteDescriptionApplied = true
            drainPendingIce(session)
            maybeRenegotiateLocked(session)
        }
    }

    /**
     * A candidate from a peer session that has not heard from us yet ([WebRtcSignal.targetSession] null) goes to
     * the session paired with it, or waits in the early buffer for the one that pairs with it; any other goes to
     * the session it names, or nowhere.
     */
    private suspend fun handleRemoteIce(signal: WebRtcSignal) {
        val remote = signal.source
        val candidate = decodeIceCandidate(signal.payload) ?: return
        val fresh = signal.targetSession == null
        // Under the creation lock: a session created for the candidate's offer takes the early ones as it is made.
        val session = sessionCreation.withLock {
            sessions.value[remote] ?: run {
                if (fresh) keepEarlyIce(remote, signal.sourceSession, candidate) else dropIce(signal)
                return
            }
        }
        val handled = session.signalMutex.withLock {
            // Replaced or ended while this waited: whatever session the peer has now decides.
            if (session.disposed.value) return@withLock false
            val belongs = if (fresh) session.remoteId == signal.sourceSession else session.owns(signal)
            when {
                belongs -> applyIce(session, candidate)
                fresh -> keepEarlyIce(remote, signal.sourceSession, candidate)
                else -> dropIce(signal)
            }
            true
        }
        if (!handled) handleRemoteIce(signal)
    }

    /** Adds [candidate] to [session]'s connection, or buffers it until a remote description is applied. Under its lock. */
    private suspend fun applyIce(session: Session, candidate: WebRtc.IceCandidate) {
        if (session.remoteDescriptionApplied) {
            addIceQuietly(session, candidate)
        } else {
            session.pendingIceCandidates.add(candidate)
            AppLog.debug(
                component = LogComponent.WEBRTC_BACKEND,
                event = LogEvent.SIGNAL_INBOUND_HANDLED,
                message = "Buffered ICE candidate (no remote description yet)",
                fields = mapOf("peer" to session.remotePeer, "buffered" to session.pendingIceCandidates.size),
            )
        }
    }

    private fun dropIce(signal: WebRtcSignal) {
        AppLog.debug(
            component = LogComponent.WEBRTC_BACKEND,
            event = LogEvent.SIGNAL_INBOUND_HANDLED,
            message = "Dropped an ICE candidate for another session",
            fields = mapOf("peer" to signal.source, "targetSession" to signal.targetSession),
        )
    }

    private fun keepEarlyIce(peer: PeerId, peerSession: WebRtcSessionId, candidate: WebRtc.IceCandidate) {
        val current = config.value
        val now = TimeSource.Monotonic.markNow()
        earlyIce.update { all ->
            val kept = all[peer].orEmpty().filter { it.received.elapsedNow() < current.earlyIceWindow }
            all + (peer to (kept + EarlyIceCandidate(candidate, peerSession, now)).takeLast(current.earlyIceMaxPerPeer))
        }
        AppLog.debug(
            component = LogComponent.WEBRTC_BACKEND,
            event = LogEvent.SIGNAL_INBOUND_HANDLED,
            message = "Kept an ICE candidate that arrived before its offer",
            fields = mapOf("peer" to peer, "peerSession" to peerSession),
        )
    }

    /**
     * [peer]'s early candidates from its session [peerSession] still within the window. Those of its other
     * sessions stay, for the session that pairs with them, until the window drops them.
     */
    private fun takeEarlyIce(peer: PeerId, peerSession: WebRtcSessionId): List<WebRtc.IceCandidate> {
        val window = config.value.earlyIceWindow
        var taken = emptyList<EarlyIceCandidate>()
        earlyIce.update { all ->
            val (mine, others) = all[peer].orEmpty()
                .filter { it.received.elapsedNow() < window }
                .partition { it.session == peerSession }
            taken = mine
            if (others.isEmpty()) all - peer else all + (peer to others)
        }
        return taken.map { it.candidate }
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
        val offer = try {
            pc.createOffer().also { pc.setLocalDescription(it) }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            failSession(session, "Renegotiation offer failed: ${e.message ?: e}")
            return
        }
        watchForAnswer(session)

        emitDescription(session, WebRtcSignalKind.OFFER, offer)
        AppLog.debug(
            component = LogComponent.WEBRTC_BACKEND,
            event = LogEvent.SIGNAL_OUTBOUND_EMITTED,
            message = "Emitted renegotiation offer",
            fields = mapOf("peer" to session.remotePeer),
        )
    }

    /**
     * Offers again on every connection with a microphone on it: the descriptions say what voices are sent in
     * ([withMicrophoneTuned]), so one exchange sets both directions.
     */
    private suspend fun renegotiateVoices() {
        for (session in sessions.value.values) {
            session.signalMutex.withLock {
                if (session.disposed.value) return@withLock
                val descriptions = listOfNotNull(session.peerConnection.localDescription?.sdp, session.remoteSdp)
                if (descriptions.none(::sendsMicrophone)) return@withLock
                session.renegotiationPending.value = true
                maybeRenegotiateLocked(session)
            }
        }
    }

    /**
     * Fails [session] if the offer it just set has no answer within [WebRtcBackendConfig.answerTimeout]: the offer
     * (or the answer) was lost, and nothing else would ever give up on it. A renegotiation's offer fails the live
     * session with its channels, as an ICE restart that does not recover must. An applied answer or a rollback
     * stops the watch ([Session.stopAnswerWatch], under the lock); the session's end cancels its scope. Under the
     * session's lock.
     */
    private fun watchForAnswer(session: Session) {
        val timeout = config.value.answerTimeout
        session.stopAnswerWatch()
        session.answerWatch = session.scope.launch {
            delay(timeout)
            session.signalMutex.withLock {
                // Stopped while this waited for the lock: the answer or a rollback came first.
                ensureActive()
                failSession(session, "Offer unanswered for $timeout")
            }
        }
    }

    /**
     * Ends [session] as failed. Deferred like [endSessionLater]: callers may run inside the session's own
     * scope (its negotiation collector), which [Session.dispose] waits for.
     */
    private fun failSession(session: Session, reason: String) =
        endSessionLater(session, WebRtcSessionEvent.Failed(peer = session.remotePeer, reason = reason))

    /** Forgets [session] (unless already replaced), frees it and reports [event]. Under its lock. */
    private suspend fun endSession(session: Session, event: WebRtcSessionEvent) {
        sessions.update { if (it[session.remotePeer] === session) it - session.remotePeer else it }
        session.dispose()
        emitSessionEvent(event)
    }

    /**
     * Ends [session] from one of its own events or callers: a broken connection is never reused, so the link
     * keeper's re-open builds a fresh one. Runs in the backend scope, under the session's lock.
     */
    private fun endSessionLater(session: Session, event: WebRtcSessionEvent) {
        scope?.launch {
            session.signalMutex.withLock { if (!session.disposed.value) endSession(session, event) }
        }
    }

    /** New ICE credentials on the next offer: the negotiation-needed it raises renegotiates the session. */
    private suspend fun restartIce(session: Session, reason: String) = session.signalMutex.withLock {
        if (session.disposed.value) return@withLock
        AppLog.info(
            component = LogComponent.WEBRTC_BACKEND,
            event = LogEvent.SESSION_STATE_CHANGED,
            message = "Restarting ICE",
            fields = mapOf("peer" to session.remotePeer, "reason" to reason),
        )
        session.iceRestarting = true
        try {
            session.peerConnection.restartIce()
        } catch (e: Exception) {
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

    /**
     * Builds [peer]'s connection and subscribes to its events; the caller holds [sessionCreation]. Created for a
     * first offer from the peer's session [peerSession], it is paired with that session from the start.
     */
    private suspend fun createSession(peer: PeerId, peerSession: WebRtcSessionId?): Session {
        check(accepting) { "WebRTC backend is stopping" }
        val local = requireNotNull(localDevice) { "WebRTC backend is not started" }
        val backendScope = requireNotNull(scope) { "WebRTC backend is not started" }
        // A failed read of the offered servers only leaves the session with the configured ones.
        val offered = guarded(
            component = LogComponent.WEBRTC_BACKEND,
            event = LogEvent.OFFERED_ICE_SERVERS_UNAVAILABLE,
            message = "Offered ICE servers unavailable, using the configured ones",
            level = LogLevel.WARN,
        ) { iceServerSource.offeredIceServers() }.orEmpty()
        val configured = config.value.iceServers
        val pc = try {
            createConnection(configured + offered)
        } catch (e: Exception) {
            if (e is CancellationException || offered.isEmpty()) throw e
            // The native side refuses the whole list for one server it dislikes; a member's offer must not cost the link.
            AppLog.warn(
                component = LogComponent.WEBRTC_BACKEND,
                event = LogEvent.OFFERED_ICE_SERVERS_UNAVAILABLE,
                message = "WebRTC refused the offered ICE servers, using the configured ones",
                fields = mapOf("error" to e.toString()),
            )
            createConnection(configured)
        }
        val sessionScope = CoroutineScope(
            backendScope.coroutineContext + SupervisorJob(backendScope.coroutineContext[Job])
        )
        val session = Session(local, peer, WebRtcSessionId.next(), pc, sessionScope, onStreamsEnded = { streams ->
            streams.forEach { stream ->
                mediaTracks.remoteEnded(stream)
                remoteStreamQueue.trySend(WebRtcRemoteStreamEvent.Ended(peer, stream))
            }
        })
        if (peerSession != null) pair(session, peerSession)
        subscribe(session)
        sessions.update { it + (peer to session) }
        return session
    }

    /** Collectors for [session]'s connection, subscribed before this returns, so no event is missed. */
    private fun subscribe(session: Session) {
        val pc = session.peerConnection
        val peer = session.remotePeer
        session.scope.launch(start = CoroutineStart.UNDISPATCHED) {
            pc.iceCandidates.collect { candidate ->
                emitSignal(session, WebRtcSignalKind.ICE, encodeIceCandidate(candidate))
            }
        }
        session.scope.launch(start = CoroutineStart.UNDISPATCHED) {
            pc.state.collect { state ->
                when (state) {
                    // An ICE restart passes through CONNECTING too: a session whose envelope channel is
                    // open stays CONNECTED (the hasSession contract), only a new one is connecting.
                    WebRtc.ConnectionState.CONNECTING ->
                        if (!session.envelopeIsOpen()) emitSessionEvent(WebRtcSessionEvent.Connecting(peer))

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
        session.scope.launch(start = CoroutineStart.UNDISPATCHED) {
            pc.trackEvents.collect { event -> onTrackEvent(session, event) }
        }
    }

    /**
     * A track [session]'s peer started or stopped sending. A removal arrives as a fresh wrapper of the same
     * native track, so streams are matched by track id.
     */
    private fun onTrackEvent(session: Session, event: TrackEvent) {
        val peer = session.remotePeer
        val trackId = event.track.id
        when (event) {
            is TrackEvent.Add -> {
                session.endRemoteStream(trackId)
                // The role travels as the sender's track id, which our own track may not carry (§13.1).
                val senderTrack = senderTrackId(session.remoteSdp, session.peerConnection, event.track) ?: trackId
                val stream = mediaTracks.remoteAdded(event.track, senderTrack)
                session.remoteStreams.update { it + (trackId to stream) }
                val kind = when (event.track.kind) {
                    WebRtcMedia.TrackType.AUDIO -> WebRtcMediaKind.AUDIO
                    WebRtcMedia.TrackType.VIDEO -> WebRtcMediaKind.VIDEO
                }
                remoteStreamQueue.trySend(WebRtcRemoteStreamEvent.Added(peer, stream, kind, senderTrack))
                AppLog.debug(
                    component = LogComponent.WEBRTC_BACKEND,
                    event = LogEvent.SESSION_STATE_CHANGED,
                    message = "Remote track added",
                    fields = mapOf("peer" to peer, "trackId" to senderTrack, "kind" to kind.name),
                )
            }

            is TrackEvent.Remove -> session.endRemoteStream(trackId)
        }
    }

    /**
     * One data channel event. Never suspends (the connection emits without waiting) and never calls into a
     * channel we track: labels and open state come from [Session]'s cache, since a tracked channel may be
     * retired or freed on another thread. Only an Open for a channel we don't track yet reads its label:
     * nothing frees a channel before it is tracked. Ktor reports a channel the remote opened only by its
     * Open event, so such an Open is an inbound channel's (or, rarely, one of ours not tracked yet).
     */
    private fun onDataChannelEvent(session: Session, event: DataChannelEvent) {
        val rtc = event.channel
        val tracked = session.lookup(rtc)
        when (event) {
            is DataChannelEvent.Open -> {
                if (tracked != null) {
                    // One of ours, retired while its Open was on the way, or already seen open at creation.
                    if (session.isRetired(rtc) || tracked.open) return
                    tracked.open = true
                    when {
                        tracked.label.startsWith(FILE_CHANNEL_PREFIX) -> onFileChannelOpen(session, tracked)
                        // An envelope channel the remote's replaced is still read, but no longer reported.
                        tracked === session.envelope -> onEnvelopeOpen(session)
                    }
                    return
                }
                val label = rtc.label
                when {
                    label.startsWith(FILE_CHANNEL_PREFIX) -> adoptInboundFileChannel(session, session.track(rtc, label))
                    label.startsWith(ENVELOPE_CHANNEL_PREFIX) -> adoptInboundEnvelopeChannel(
                        session,
                        session.track(rtc, label)
                    )

                    else -> {
                        AppLog.warn(
                            component = LogComponent.WEBRTC_BACKEND,
                            event = LogEvent.SESSION_STATE_CHANGED,
                            message = "Closed an inbound data channel of unknown kind",
                            fields = mapOf("peer" to session.remotePeer, "label" to label),
                        )
                        session.retire(session.track(rtc, label))
                    }
                }
            }

            is DataChannelEvent.Closed -> {
                if (tracked == null) return
                tracked.open = false
                // The envelope channel is the session's usability predicate (hasSession reads it), so losing
                // it ends the session: it surfaces as Closed rather than a stale CONNECTED, and the next open
                // builds a fresh connection. Explicit teardowns stop this collector first, so no double emit.
                if (tracked === session.envelope) {
                    endSessionLater(session, WebRtcSessionEvent.Closed(session.remotePeer))
                    return
                }
                // A file channel's reader drains what it received, then closes the inbound side. Ours or the
                // remote's close, the native object is freed now that its Closed has arrived.
                session.scope.launch { session.signalMutex.withLock { session.free(tracked) } }
            }

            is DataChannelEvent.BufferedAmountLow -> if (tracked != null && session.fileChannel(tracked.label) === tracked) {
                // The threshold is a plain field: the event means the amount dropped to it.
                fileInbox?.bufferedAmountChanged(
                    FileChannelId(session.remotePeer, tracked.label),
                    rtc.bufferedAmountLowThreshold,
                )
            }

            is DataChannelEvent.Closing, is DataChannelEvent.Error -> Unit
        }
    }

    /**
     * Whether [channel], just created, is open already: on a connection whose transport is up, the stack opens
     * a new channel inside the create call, before Ktor observes it, so no Open event follows. Read once,
     * under the session lock, while the channel is surely alive.
     */
    private fun openedAtCreation(channel: Session.Tracked): Boolean {
        if (channel.open || channel.rtc.state != WebRtc.DataChannel.State.OPEN) return false
        channel.open = true
        return true
    }

    private fun onEnvelopeOpen(session: Session) {
        session.envelopeChannelOpen.complete(Unit)
        // Align session events with the hasSession contract: Connected means the envelope channel can carry
        // data, not just that the connection is up.
        emitSessionEvent(WebRtcSessionEvent.Connected(session.remotePeer))
    }

    private fun onFileChannelOpen(session: Session, channel: Session.Tracked) {
        session.fileChannelOpen(channel.label).complete(Unit)
        emitFileChannelEvent(WebRtcFileChannelEvent.Active(FileChannelId(session.remotePeer, channel.label)))
    }

    /** Takes over the envelope channel the remote opened (it replaces ours if we had one). */
    private fun adoptInboundEnvelopeChannel(session: Session, channel: Session.Tracked) {
        if (session.disposed.value) {
            // Freed with the session once its collectors stop.
            session.retire(channel)
            return
        }
        AppLog.debug(
            component = LogComponent.WEBRTC_BACKEND,
            event = LogEvent.SESSION_STATE_CHANGED,
            message = "Attached inbound envelope channel",
            fields = mapOf("peer" to session.remotePeer, "label" to channel.label),
        )
        attachEnvelopeChannel(session, channel)
        channel.open = true
        onEnvelopeOpen(session)
    }

    /**
     * Takes over a file channel the remote opened. Its reliability is not checked: we create every file
     * channel reliable (see [fileChannel]), and a peer that opens a lossy one only stalls its own fetch,
     * which the block list and the stall trigger already handle.
     */
    private fun adoptInboundFileChannel(session: Session, channel: Session.Tracked) {
        AppLog.debug(
            component = LogComponent.WEBRTC_BACKEND,
            event = LogEvent.SESSION_STATE_CHANGED,
            message = "Attached inbound file channel",
            fields = mapOf("peer" to session.remotePeer, "label" to channel.label),
        )
        if (!attachFileChannel(session, channel)) return
        channel.open = true
        emitFileChannelEvent(WebRtcFileChannelEvent.Adding(FileChannelId(session.remotePeer, channel.label)))
        onFileChannelOpen(session, channel)
    }

    /** Makes [channel] [session]'s envelope channel and starts reading it. */
    private fun attachEnvelopeChannel(session: Session, channel: Session.Tracked) {
        session.setEnvelope(channel)
        session.scope.launch {
            for (message in channel.rtc) {
                val bytes = message.binaryOrNull() ?: continue
                // Data arriving proves the channel's path works again after an ICE restart.
                session.iceRestarting = false
                incomingDataFlow.emit(WebRtcEnvelopeFrame(source = session.remotePeer, payload = bytes))
            }
        }
    }

    /**
     * Makes [channel] one of [session]'s file channels and feeds its messages to the inbox. False (and the
     * channel retired) when the session or the backend is already torn down.
     */
    private fun attachFileChannel(session: Session, channel: Session.Tracked): Boolean {
        val id = FileChannelId(session.remotePeer, channel.label)
        val inbox = fileInbox
        if (inbox == null || session.disposed.value) {
            // Nothing will ever read it; it is freed with the session.
            session.retire(channel)
            return false
        }
        session.putFileChannel(channel)
        inbox.open(id) { emitFileChannelEvent(WebRtcFileChannelEvent.Removed(id)) }
        session.scope.launch {
            try {
                for (message in channel.rtc) {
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
        if (payload.size > WEBRTC_MAX_PAYLOAD_BYTES) {
            throw TransportException.PayloadTooLarge(sizeBytes = payload.size, limitBytes = WEBRTC_MAX_PAYLOAD_BYTES)
        }
    }

    /**
     * Queues a signal from [session] to its peer, naming the peer's session it is paired with (none before), and
     * judging at emit time whether [session]'s own envelope channel may carry it.
     */
    private fun emitDescription(session: Session, kind: WebRtcSignalKind, description: WebRtc.SessionDescription) {
        val tuned = withMicrophoneTuned(description.sdp, session.remoteSdp, mediaTracks.voiceLimit.value)
        emitSignal(session, kind, tuned.encodeToByteArray())
    }

    private fun emitSignal(session: Session, kind: WebRtcSignalKind, payload: ByteArray) {
        val signal = WebRtcSignal(
            kind = kind,
            source = session.localPeer,
            target = session.remotePeer,
            sourceSession = session.localId,
            targetSession = session.remoteId,
            payload = payload,
        )
        val overSession = session.canCarrySignals()
        AppLog.debug(
            component = LogComponent.WEBRTC_BACKEND,
            event = LogEvent.SIGNAL_OUTBOUND_EMITTED,
            message = "Emitting outbound WebRTC signal",
            fields = mapOf(
                "kind" to kind.name,
                "target" to signal.target,
                "overSession" to overSession,
                "session" to signal.sourceSession,
                "peerSession" to signal.targetSession,
            ),
        )
        signalQueue.trySend(OutgoingWebRtcSignal(signal, overSession))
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
     * readers; [dispose] stops them before freeing anything, so a teardown never reports itself and no
     * collector touches a freed object.
     */
    private class Session(
        val localPeer: PeerId,
        val remotePeer: PeerId,
        /** Named in every signal this session sends, and in those meant for it. */
        val localId: WebRtcSessionId,
        val peerConnection: WebRtcPeerConnection,
        val scope: CoroutineScope,
        private val onStreamsEnded: (List<RemoteStreamId>) -> Unit,
    ) {
        val signalMutex = Mutex()
        val disposed = MutableStateFlow(false)

        /**
         * The peer's session this one is paired with: the first whose SDP it applied (an offer it answered, or
         * the answer to its own). Null until then. Written under [signalMutex].
         */
        @Volatile
        var remoteId: WebRtcSessionId? = null

        /** Whether [signal] is meant for this session: it names it, from the paired session (any, before pairing). */
        fun owns(signal: WebRtcSignal): Boolean {
            val paired = remoteId
            return signal.targetSession == localId && (paired == null || paired == signal.sourceSession)
        }

        /** One data channel we hold: its label, read once while alive, and our own view of whether it is open. */
        class Tracked(val rtc: WebRtcDataChannel, val label: String) {
            @Volatile
            var open: Boolean = false
        }

        // Every channel this session holds, including retired ones not freed yet, by identity: the event
        // handler finds labels here instead of asking the (maybe freed) channel.
        private val known = MutableStateFlow<Map<WebRtcDataChannel, Tracked>>(emptyMap())

        // Shut and waiting for their Closed event to be freed.
        private val retired = MutableStateFlow<Set<WebRtcDataChannel>>(emptySet())

        /** The current envelope channel; one it replaced stays in [known] until freed. */
        @Volatile
        var envelope: Tracked? = null
            private set

        private val fileChannels = MutableStateFlow<Map<String, Tracked>>(emptyMap())
        private val fileChannelOpens = MutableStateFlow<Map<String, CompletableDeferred<Unit>>>(emptyMap())

        @Volatile
        var remoteDescriptionApplied: Boolean = false

        /**
         * The remote description last handed to the connection, kept as text for [senderTrackId]: libwebrtc's own
         * `remote_description()` is a raw pointer that the next description frees, so it is read only under
         * [signalMutex], and the track events that need it arrive outside it. Set before applying, so it is in
         * place when the tracks the description adds are announced.
         */
        @Volatile
        var remoteSdp: String? = null

        // Guarded by signalMutex.
        val pendingIceCandidates = mutableListOf<WebRtc.IceCandidate>()

        // An atomic flag, also written outside signalMutex.
        val renegotiationPending = MutableStateFlow(false)

        /** Our senders by the id of the tracks they send (one per role), kept while paused. Guarded by signalMutex. */
        val senders = mutableMapOf<String, WebRtc.RtpSender>()

        /** The local source each sender sends now, as source to track id; a paused sender has none. Guarded by signalMutex. */
        val sending = mutableMapOf<LocalSourceId, String>()

        /** The peer's live streams by its track id. Written by the track collector, emptied by [dispose]. */
        val remoteStreams = MutableStateFlow<Map<String, RemoteStreamId>>(emptyMap())

        fun endRemoteStream(trackId: String) {
            val stream = remoteStreams.getAndUpdate { it - trackId }[trackId] ?: return
            onStreamsEnded(listOf(stream))
        }

        /** Completed by the session's first envelope channel Open, ours or the remote's; failed on dispose. */
        val envelopeChannelOpen = CompletableDeferred<Unit>()

        /** The pending ICE restart of a connection that went DISCONNECTED; cancelled when it reconnects. */
        @Volatile
        var disconnectGrace: Job? = null

        /** Fails the session if our pending offer stays unanswered ([watchForAnswer]). Guarded by signalMutex. */
        var answerWatch: Job? = null

        fun stopAnswerWatch() {
            answerWatch?.cancel()
            answerWatch = null
        }

        /**
         * An ICE restart, ours or the remote's, that this session's envelope channel has not yet proven over:
         * the old path may be dead, so its signals go over Tor. Cleared by the next frame the channel receives.
         */
        @Volatile
        var iceRestarting: Boolean = false

        /**
         * Whether this session's own envelope channel may carry its signals (design §7.3): open, on a
         * connected peer connection, and not in an ICE restart.
         */
        fun canCarrySignals(): Boolean =
            envelopeIsOpen() && !iceRestarting && isConnected()

        fun isConnected(): Boolean = peerConnection.state.value == WebRtc.ConnectionState.CONNECTED

        fun track(rtc: WebRtcDataChannel, label: String): Tracked =
            Tracked(rtc, label).also { tracked -> known.update { it + (rtc to tracked) } }

        fun lookup(rtc: WebRtcDataChannel): Tracked? = known.value[rtc]

        fun isRetired(rtc: WebRtcDataChannel): Boolean = rtc in retired.value

        fun envelopeIsOpen(): Boolean = envelope?.open == true

        fun setEnvelope(channel: Tracked) {
            envelope = channel
        }

        fun fileChannel(label: String): Tracked? = fileChannels.value[label]

        fun fileChannelOpen(label: String): CompletableDeferred<Unit> {
            val fresh = CompletableDeferred<Unit>()
            return fileChannelOpens.updateAndGet { if (label in it) it else it + (label to fresh) }[label] ?: fresh
        }

        fun putFileChannel(channel: Tracked) {
            fileChannels.update { it + (channel.label to channel) }
            fileChannelOpen(channel.label)
        }

        /**
         * Shuts [channel] (it stops sending and receiving) and drops it from the session, but keeps its native
         * object until its Closed event ([free]) or the session ([dispose]): the event handler may still be
         * looking at it. Under [signalMutex], or on the event collector for a channel only it knows.
         */
        fun retire(channel: Tracked) {
            channel.open = false
            forget(channel)
            retired.update { it + channel.rtc }
            closeQuietly("channel ${channel.label}") { channel.rtc.closeTransport() }
        }

        /** Frees [channel]'s native object after its Closed event. Under [signalMutex]. */
        fun free(channel: Tracked) {
            if (disposed.value || known.value[channel.rtc] !== channel) return
            forget(channel)
            known.update { it - channel.rtc }
            retired.update { it - channel.rtc }
            closeQuietly("channel ${channel.label}") { channel.rtc.close() }
        }

        private fun forget(channel: Tracked) {
            if (envelope === channel) envelope = null
            if (fileChannels.value[channel.label] === channel) {
                fileChannels.update { it - channel.label }
                fileChannelOpens.update { it - channel.label }
            }
        }

        /**
         * Stops the collectors and readers, then frees every channel and the connection. Under [signalMutex]
         * (no send runs meanwhile) and never from [scope] itself, which it waits for.
         */
        suspend fun dispose() {
            if (!disposed.compareAndSet(expect = false, update = true)) return
            scope.coroutineContext[Job]?.cancelAndJoin()
            // The remote tracks die with the connection: their holders let go first.
            onStreamsEnded(remoteStreams.getAndUpdate { emptyMap() }.values.toList())
            senders.clear()
            sending.clear()
            // Senders waiting for a channel to open fail now instead of at their timeout.
            val closed = IllegalStateException("WebRTC session to $remotePeer closed")
            envelopeChannelOpen.completeExceptionally(closed)
            fileChannelOpens.getAndUpdate { emptyMap() }.values.forEach { it.completeExceptionally(closed) }
            envelope = null
            fileChannels.value = emptyMap()
            retired.value = emptySet()
            for ((rtc, channel) in known.getAndUpdate { emptyMap() }) {
                closeQuietly("channel ${channel.label}") { rtc.close() }
            }
            closeQuietly("peer connection") { peerConnection.close() }
        }

        suspend fun drainEnvelopeChannel(timeout: Duration) {
            withTimeoutOrNull(timeout) {
                while (true) {
                    val buffered = signalMutex.withLock {
                        if (disposed.value) null else envelope?.rtc?.bufferedAmount
                    } ?: break
                    if (buffered <= 0) break
                    delay(10.milliseconds)
                }
            }
        }
    }

    private companion object {
        const val ENVELOPE_CHANNEL_PREFIX = "yapyap-env-"
    }
}

/**
 * Closes a channel or connection during teardown. It may already be closed by the remote or by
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
 * Every data channel's parameters, envelope and file alike: reliable (ordered, no retransmit or lifetime limit), as
 * the protocol assumes. Messages a channel receives wait in an unbounded buffer, never dropped: the outbox caps and
 * the file fetch's credit window bound what a peer sends.
 */
internal fun WebRtcDataChannelOptions.reliableChannel() {
    ordered = true
    receiveOptions = { capacity = Channel.UNLIMITED }
}

/** An offer with ICE credentials other than the current remote description's: the remote restarts ICE. */
private fun isIceRestart(current: WebRtc.SessionDescription?, offer: WebRtc.SessionDescription): Boolean {
    val currentUfrag = current?.sdp?.iceUfrag() ?: return false
    return offer.sdp.iceUfrag() != currentUfrag
}

private fun String.iceUfrag(): String? =
    lineSequence().firstOrNull { it.startsWith(ICE_UFRAG_PREFIX) }?.removePrefix(ICE_UFRAG_PREFIX)?.trim()

private const val ICE_UFRAG_PREFIX = "a=ice-ufrag:"

/**
 * Whether [answerSdp] answers [offerSdp]'s media sections: the same kinds and mids in the same order. A full `m=`
 * line may differ (an answer rejects a section with port 0), so only the section's kind and `a=mid` are compared.
 * Null [offerSdp] skips the check.
 */
internal fun answerMatchesOffer(offerSdp: String?, answerSdp: String): Boolean {
    if (offerSdp == null) return true
    val offer = mediaSections(offerSdp)
    val answer = mediaSections(answerSdp)
    return offer.size == answer.size && offer.zip(answer).all { (offered, answered) ->
        offered.kind == answered.kind && (answered.mid == null || offered.mid == answered.mid)
    }
}

private data class MediaSection(val kind: String, val mid: String?)

private fun mediaSections(sdp: String): List<MediaSection> {
    val sections = mutableListOf<MediaSection>()
    var kind: String? = null
    var mid: String? = null
    for (line in sdp.lineSequence()) {
        if (line.startsWith("m=")) {
            kind?.let { sections += MediaSection(it, mid) }
            kind = line.removePrefix("m=").substringBefore(' ').trim()
            mid = null
        } else if (kind != null && line.startsWith("a=mid:")) {
            mid = line.removePrefix("a=mid:").trim()
        }
    }
    kind?.let { sections += MediaSection(it, mid) }
    return sections
}

/**
 * An offer older than the remote description already applied: the same SDP session (`o=` session id) with a
 * version no newer. libwebrtc raises the version on every description it creates, so a later offer always has a
 * higher one; a new connection on the remote has a new session id and is never stale.
 */
private fun isStaleOffer(current: WebRtc.SessionDescription?, offerSdp: String): Boolean {
    val applied = current?.sdp?.sdpOrigin() ?: return false
    val offer = offerSdp.sdpOrigin() ?: return false
    return offer.first == applied.first && offer.second <= applied.second
}

/** The `o=` line's session id and version. */
private fun String.sdpOrigin(): Pair<String, Long>? {
    val fields = lineSequence().firstOrNull { it.startsWith("o=") }?.split(' ') ?: return null
    val version = fields.getOrNull(2)?.trim()?.toLongOrNull() ?: return null
    return fields.getOrNull(1)?.let { it to version }
}

/** Drops every element queued in this channel now, without waiting for more. */
private fun ReceiveChannel<*>.discardQueued() {
    do {
        val taken = tryReceive()
    } while (taken.isSuccess)
}
