package org.yapyap.transport.tor.transport

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.internal.SynchronizedObject
import kotlinx.coroutines.internal.synchronized
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.BinaryEnvelope
import org.yapyap.transport.TransportException
import org.yapyap.transport.session.SessionPhase
import org.yapyap.transport.tor.TorIncomingEnvelope
import org.yapyap.transport.tor.TorLinkId
import org.yapyap.transport.tor.TorSessionState
import org.yapyap.transport.tor.backend.TOR_MAX_PAYLOAD_BYTES
import org.yapyap.transport.tor.backend.TorBackend
import org.yapyap.transport.tor.backend.TorBackendConfig
import org.yapyap.transport.tor.backend.TorDuplex
import org.yapyap.transport.tor.backend.TorHealth
import org.yapyap.transport.tor.backend.TorInboundStream
import org.yapyap.transport.tor.backend.TorPublishState
import org.yapyap.transport.tor.backend.TorRecoveryStep
import org.yapyap.transport.tor.backend.TorStreamRecordType
import org.yapyap.transport.tor.backend.onionMatches
import org.yapyap.transport.tor.backend.readTorStreamRecord
import org.yapyap.transport.tor.backend.writeTorStreamRecord
import kotlin.concurrent.Volatile
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Tor transport over a [TorBackend]: every envelope travels on a stream (the record protocol
 * in [TorStreamRecordType]); one-shot frames from older builds are still received.
 *
 * Every open stream is a *link*. A link we dialed becomes the session to its target once the
 * far end sends ACCEPT; a link someone dialed us on only carries replies until
 * [adoptInbound] makes it the session to an authenticated endpoint. Each link sends
 * keepalives when idle and closes once nothing has arrived for `sessionIdleTimeout`, which is
 * how a vanished peer is noticed. While it carries our envelopes it is held to a much shorter
 * `sessionResponseTimeout`: each burst ends with an [TorStreamRecordType.ECHO] the far end
 * must answer.
 *
 * A send with no link to its target dials one on demand. Such a link, like an inbound one
 * that was never adopted, is *transient*: it closes after `transientLinkIdleTimeout` without
 * envelopes, unless [openSession] asked for that endpoint (then it is kept like any session).
 *
 * When both sides dial each other, both links stay usable; the side whose onion sorts higher
 * closes its own dialed link once it has adopted the other one, so the pair converges on the
 * link dialed by the lower onion without either side ever being left without a session.
 *
 * A far end that dials us although our dialed link looks open may have started again, which Tor
 * doesn't tell us. That link is then in doubt: it is asked for an answer, and the new link is
 * the session until it gives one.
 */
@OptIn(InternalCoroutinesApi::class)
internal class DefaultTorTransport(
    private val backend: TorBackend,
    private val config: StateFlow<TorBackendConfig> = MutableStateFlow(TorBackendConfig()),
) : TorTransport {

    private val incomingFlow = MutableSharedFlow<TorIncomingEnvelope>(replay = 1, extraBufferCapacity = 64)
    private var scope: CoroutineScope? = null
    private var frameCollectorJob: Job? = null

    @Volatile
    private var started = false

    @Volatile
    private var localEndpoint: TorEndpoint? = null

    override val localTorEndpoint: TorEndpoint?
        get() = localEndpoint

    override val incoming: Flow<TorIncomingEnvelope> = incomingFlow.asSharedFlow()

    override val publishState: StateFlow<TorPublishState>
        get() = backend.publishState

    override val health: StateFlow<TorHealth>
        get() = backend.health

    override val recovery: StateFlow<TorRecoveryStep?>
        get() = backend.recovery

    private val lock = SynchronizedObject()
    private val links = mutableMapOf<TorLinkId, Link>()
    private val dialing = mutableMapOf<TorEndpoint, Job>()

    /** Endpoints [openSession] asked for: their links are kept, not transient. */
    private val requested = mutableSetOf<TorEndpoint>()

    /** Why the last dial to an endpoint failed, for a send that was waiting on it. */
    private val dialFailures = mutableMapOf<TorEndpoint, Exception>()
    private var nextLinkId = 1L

    private val _sessionStates = MutableStateFlow<Map<TorEndpoint, TorSessionState>>(emptyMap())
    override val sessionStates: StateFlow<Map<TorEndpoint, TorSessionState>> = _sessionStates.asStateFlow()

    private inner class Link(
        val id: TorLinkId,
        /** Where its packets come from: the dialed target, or the dialer's claim. */
        val remote: TorEndpoint,
        val outbound: Boolean,
        val duplex: TorDuplex,
    ) {
        val writeLock = Mutex()
        val accepted = CompletableDeferred<Unit>()
        val openedAt: TimeMark = TimeSource.Monotonic.markNow()

        @Volatile
        var lastReceived: TimeMark = TimeSource.Monotonic.markNow()

        @Volatile
        var lastSent: TimeMark = TimeSource.Monotonic.markNow()

        /** Since when an envelope we sent has had no answer of any kind (null: nothing outstanding). */
        @Volatile
        var unansweredSince: TimeMark? = null

        /** Last envelope either way (keepalives and ACCEPT excluded): what a transient link lives on. */
        @Volatile
        var lastData: TimeMark = TimeSource.Monotonic.markNow()

        @Volatile
        var closed = false

        /** The far end dialed us anew and nothing came on this link since: only used when there is no other. */
        @Volatile
        var inDoubt = false

        /** The endpoint this link is a session to; null while it only carries replies. */
        @Volatile
        var sessionKey: TorEndpoint? = null

        var job: Job? = null

        /** Whether it was dialed by the lower onion of the pair (the one both sides keep). */
        val dialedByLower: Boolean
            get() {
                val local = localEndpoint?.onionAddress?.lowercase() ?: return outbound
                val far = remote.onionAddress.lowercase()
                return if (outbound) local < far else far < local
            }

        /** Open, a session to [endpoint], and (when we dialed it) already accepted by the far end. */
        fun isUsableFor(endpoint: TorEndpoint): Boolean =
            !closed && sessionKey == endpoint && (!outbound || accepted.isCompleted)
    }

    override suspend fun start(): TorEndpoint {
        check(!started) { "Tor transport is already started" }

        val localEndpoint = backend.start()
        this.localEndpoint = localEndpoint

        val localScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scope = localScope

        frameCollectorJob = localScope.launch {
            // Older builds' one-shot frames: no link, so replies to them dial back.
            backend.incomingFrames.collect { frame -> emitEnvelope(frame.source, frame.payload, link = null) }
        }
        localScope.launch {
            backend.incomingStreams.collect { stream -> acceptInbound(stream) }
        }
        require(frameCollectorJob?.isActive == true)
        started = true
        AppLog.info(
            component = LogComponent.TOR_TRANSPORT,
            event = LogEvent.STARTED,
            message = "Tor transport started",
            fields = mapOf("localEndpoint" to localEndpoint.onionAddress, "port" to localEndpoint.port),
        )
        return localEndpoint
    }

    override suspend fun stop() {
        if (!started) return
        started = false
        val open = synchronized(lock) {
            dialing.values.forEach { it.cancel() }
            dialing.clear()
            requested.clear()
            dialFailures.clear()
            links.values.toList()
        }
        open.forEach { closeLink(it, "transport stopped") }
        frameCollectorJob?.cancel()
        frameCollectorJob = null
        scope?.cancel()
        runCatching { backend.stop() }
        scope = null
        localEndpoint = null
        _sessionStates.value = emptyMap()
        AppLog.info(
            component = LogComponent.TOR_TRANSPORT,
            event = LogEvent.STOPPED,
            message = "Tor transport stopped",
        )
    }

    override suspend fun refreshOnionLookups(): Boolean = backend.refreshOnionLookups()

    override suspend fun send(target: TorEndpoint, envelope: BinaryEnvelope, budget: Duration?, via: TorLinkId?) {
        check(started) { "Tor transport must be started before send" }
        val payload = envelope.encode()
        val limit = TOR_MAX_PAYLOAD_BYTES
        if (payload.size > limit) throw TransportException.PayloadTooLarge(sizeBytes = payload.size, limitBytes = limit)
        val path = when {
            via != null && sendOnLink(linkOrNull(via), payload) -> "reply-link"
            sendOnSession(target, payload) -> "session"
            else -> {
                dialAndAwait(target, budget)
                if (!sendOnSession(target, payload)) throw dialFailure(target)
                "dialed"
            }
        }
        AppLog.debug(
            component = LogComponent.TOR_TRANSPORT,
            event = LogEvent.SIGNAL_OUTBOUND_EMITTED,
            message = "Sent Tor envelope",
            fields = mapOf(
                "packetType" to envelope.packetType.name,
                "target" to target.onionAddress,
                "targetPort" to target.port,
                "path" to path,
            ),
        )
    }

    override suspend fun connect(target: TorEndpoint, budget: Duration?) {
        check(started) { "Tor transport must be started before connecting" }
        if (hasSession(target)) return
        dialAndAwait(target, budget)
        if (!hasSession(target)) throw dialFailure(target)
    }

    /** Why there is no session to [target] after a dial. */
    private fun dialFailure(target: TorEndpoint): Exception =
        synchronized(lock) { dialFailures.remove(target) }
            ?: TransportException.TorException.SessionClosed("no Tor stream to ${target.onionAddress}")

    /**
     * Dials [target] (or joins a dial already under way) and waits for it to connect or fail, or for the far end's
     * own stream to become the session meanwhile.
     */
    private suspend fun dialAndAwait(target: TorEndpoint, budget: Duration?) {
        val job = synchronized(lock) {
            if (sessionLinkLocked(target) != null) return
            dialFailures.remove(target)
            startDialLocked(target, budget) ?: return
        }
        coroutineScope {
            val connected = launch { sessionStatesOf(target).first { it.phase == SessionPhase.CONNECTED } }
            select {
                job.onJoin {}
                connected.onJoin {}
            }
            connected.cancel()
        }
    }

    /** Null when the transport is stopped. Must hold [lock]. */
    private fun startDialLocked(target: TorEndpoint, budget: Duration?): Job? {
        dialing[target]?.let { return it }
        val localScope = scope ?: return null
        setStateLocked(target, SessionPhase.NEGOTIATING, null)
        val job = localScope.launch(start = CoroutineStart.LAZY) { dial(target, budget) }
        dialing[target] = job
        job.start()
        return job
    }

    override fun hasSession(key: TorEndpoint): Boolean = synchronized(lock) { sessionLinkLocked(key) != null }

    override suspend fun openSession(key: TorEndpoint) {
        check(started) { "Tor transport must be started before opening a session" }
        synchronized(lock) {
            requested += key
            if (sessionLinkLocked(key) == null) startDialLocked(key, budget = null)
        }
    }

    override suspend fun closeSession(key: TorEndpoint) {
        val toClose = synchronized(lock) {
            requested -= key
            dialing.remove(key)?.cancel()
            links.values.filter { it.sessionKey == key }
        }
        toClose.forEach { closeLink(it, "closed locally") }
        synchronized(lock) {
            if (sessionLinkLocked(key) == null && _sessionStates.value[key]?.phase == SessionPhase.NEGOTIATING) {
                setStateLocked(key, SessionPhase.CLOSED, "closed locally")
            }
        }
    }

    override fun adoptInbound(link: TorLinkId, endpoint: TorEndpoint): Boolean {
        val superseded = mutableListOf<Link>()
        val doubted = mutableListOf<Link>()
        val adopted = synchronized(lock) {
            val candidate = links[link] ?: return false
            if (candidate.closed) return false
            if (candidate.outbound) return candidate.sessionKey == endpoint
            if (!onionMatches(
                    candidate.remote.onionAddress,
                    endpoint.onionAddress
                ) || candidate.remote.port != endpoint.port
            ) {
                return false
            }
            if (candidate.sessionKey == endpoint) return true
            // The far end dialed again: its earlier stream is dead or about to be.
            superseded += links.values.filter { !it.outbound && it.sessionKey == endpoint }
            candidate.sessionKey = endpoint
            superseded += duplicatesToDropLocked(endpoint)
            doubted += links.values.filter {
                it.outbound && it.isUsableFor(endpoint) && it !in superseded &&
                        it.lastReceived.elapsedNow() > candidate.openedAt.elapsedNow()
            }
            doubted.forEach { it.inDoubt = true }
            refreshStateLocked(endpoint, null)
            candidate
        }
        doubted.forEach { link -> scope?.launch { runCatching { requestAnswer(link) } } }
        superseded.forEach { closeLink(it, "superseded") }
        AppLog.info(
            component = LogComponent.TOR_TRANSPORT,
            event = LogEvent.SESSION_STATE_CHANGED,
            message = "Adopted inbound Tor stream as session",
            fields = mapOf("endpoint" to endpoint.onionAddress, "link" to adopted.id.value),
        )
        return true
    }

    // ---- links ---------------------------------------------------------------------------

    private suspend fun dial(target: TorEndpoint, budget: Duration?) {
        val configSnapshot = config.value
        var link: Link? = null
        try {
            val duplex = backend.openStream(target, budget ?: configSnapshot.sessionDialBudget)
            link = register(duplex, remote = target, outbound = true)
            if (link == null) {
                duplex.close()
                return
            }
            link.sessionKey = target
            startLink(link)
            val accepted = withTimeoutOrNull(configSnapshot.sessionAcceptTimeout) { link.accepted.await() }
            if (accepted == null) {
                closeLink(link, "not accepted")
                markDialFailed(
                    target,
                    "far end did not accept the stream",
                    TransportException.TorException.SessionClosed("${target.onionAddress} did not accept the stream"),
                )
            }
        } catch (e: CancellationException) {
            link?.let { closeLink(it, "dial cancelled") }
            throw e
        } catch (e: Exception) {
            link?.let { closeLink(it, "dial failed") }
            markDialFailed(target, e.message ?: e::class.simpleName ?: "dial failed", e)
        } finally {
            val self = currentCoroutineContext()[Job]
            synchronized(lock) { if (dialing[target] === self) dialing.remove(target) }
        }
    }

    private fun acceptInbound(stream: TorInboundStream) {
        val link = register(stream.duplex, remote = stream.source, outbound = false)
        if (link == null) {
            stream.duplex.close()
            AppLog.warn(
                component = LogComponent.TOR_TRANSPORT,
                event = LogEvent.SESSION_FAILED,
                message = "Refused inbound Tor stream",
                fields = mapOf("source" to stream.source.onionAddress),
            )
            return
        }
        startLink(link)
    }

    /** Null when stopped, or (inbound) when the inbound or unadopted-inbound cap is reached. */
    private fun register(duplex: TorDuplex, remote: TorEndpoint, outbound: Boolean): Link? = synchronized(lock) {
        if (!started) return null
        if (!outbound) {
            val configSnapshot = config.value
            val inbound = links.values.filter { !it.outbound }
            if (inbound.size >= configSnapshot.maxInboundSessions) return null
            if (inbound.count { it.sessionKey == null } >= configSnapshot.maxUnadoptedInbound) return null
        }
        val link = Link(TorLinkId(nextLinkId++), remote, outbound, duplex)
        links[link.id] = link
        link
    }

    private fun startLink(link: Link) {
        val localScope = scope ?: return closeLink(link, "transport stopped")
        link.job = localScope.launch {
            var reason = "closed by far end"
            try {
                if (!link.outbound) writeRecord(link, TorStreamRecordType.ACCEPT)
                coroutineScope {
                    val keepalive = launch { keepaliveLoop(link) }
                    readLoop(link)
                    keepalive.cancel()
                }
            } catch (e: CancellationException) {
                reason = "cancelled"
                throw e
            } catch (e: Exception) {
                reason = e.message ?: e::class.simpleName ?: "stream error"
            } finally {
                closeLink(link, reason)
            }
        }
    }

    private suspend fun readLoop(link: Link) {
        while (true) {
            val record = readTorStreamRecord(link.duplex.input, TOR_MAX_PAYLOAD_BYTES)
            link.lastReceived = TimeSource.Monotonic.markNow()
            link.unansweredSince = null
            if (link.inDoubt) clearDoubt(link)
            when (record.type) {
                TorStreamRecordType.ACCEPT -> if (link.outbound && !link.accepted.isCompleted) onAccepted(link)
                TorStreamRecordType.DATA -> {
                    link.lastData = TimeSource.Monotonic.markNow()
                    emitEnvelope(link.remote, record.payload, link.id)
                }
                TorStreamRecordType.ECHO -> answerEcho(link)
                TorStreamRecordType.KEEPALIVE, null -> Unit
            }
        }
    }

    private fun clearDoubt(link: Link) = synchronized(lock) {
        link.inDoubt = false
        link.sessionKey?.let { refreshStateLocked(it, null) }
    }

    /** Off the read loop, so a slow write never stalls reading. */
    private fun answerEcho(link: Link) {
        scope?.launch { runCatching { writeRecord(link, TorStreamRecordType.KEEPALIVE) } }
    }

    private suspend fun keepaliveLoop(link: Link) {
        while (true) {
            val configSnapshot = config.value
            delay(
                minOf(configSnapshot.sessionKeepaliveInterval, configSnapshot.sessionResponseTimeout) /
                        configSnapshot.sessionLivenessChecksPerInterval
            )
            if (link.lastReceived.elapsedNow() >= configSnapshot.sessionIdleTimeout) {
                throw TransportException.TorException.SessionClosed("nothing received for ${configSnapshot.sessionIdleTimeout}")
            }
            if ((link.unansweredSince?.elapsedNow() ?: Duration.ZERO) >= configSnapshot.sessionResponseTimeout) {
                throw TransportException.TorException.SessionClosed("no answer to a send for ${configSnapshot.sessionResponseTimeout}")
            }
            if (isTransient(link) && link.lastData.elapsedNow() >= configSnapshot.transientLinkIdleTimeout) {
                throw TransportException.TorException.SessionClosed("transient, unused for ${configSnapshot.transientLinkIdleTimeout}")
            }
            if (link.lastSent.elapsedNow() >= configSnapshot.sessionKeepaliveInterval) {
                writeRecord(link, TorStreamRecordType.KEEPALIVE)
            }
        }
    }

    /** Dialed for a send nobody asked to keep, or inbound and never adopted. */
    private fun isTransient(link: Link): Boolean = synchronized(lock) {
        val key = link.sessionKey
        if (link.outbound) key !in requested else key == null
    }

    private fun onAccepted(link: Link) {
        val endpoint = link.remote
        val dropped = synchronized(lock) {
            if (link.closed) return
            link.accepted.complete(Unit)
            val dropped = duplicatesToDropLocked(endpoint)
            refreshStateLocked(endpoint, null)
            dropped
        }
        dropped.forEach { closeLink(it, "superseded") }
        AppLog.info(
            component = LogComponent.TOR_TRANSPORT,
            event = LogEvent.SESSION_STATE_CHANGED,
            message = "Tor session connected",
            fields = mapOf("endpoint" to endpoint.onionAddress, "link" to link.id.value),
        )
    }

    /**
     * Our own dialed links to [endpoint] that should go now that the far end's link is usable
     * too: only on the side whose onion sorts higher (the other side keeps its dialed link,
     * which is the one we adopted). Never leaves [endpoint] without a usable link.
     */
    private fun duplicatesToDropLocked(endpoint: TorEndpoint): List<Link> {
        val usable = links.values.filter { it.isUsableFor(endpoint) }
        val ours = usable.filter { it.outbound && !it.dialedByLower }
        val theirs = usable.filter { !it.outbound && it.dialedByLower }
        return if (theirs.isNotEmpty()) ours else emptyList()
    }

    private fun sessionLinkLocked(endpoint: TorEndpoint): Link? =
        links.values.filter { it.isUsableFor(endpoint) }
            .sortedWith(
                compareBy<Link> { it.inDoubt }.thenByDescending { it.dialedByLower }.thenByDescending { it.id.value },
            )
            .firstOrNull()

    private fun linkOrNull(id: TorLinkId): Link? = synchronized(lock) { links[id]?.takeIf { !it.closed } }

    /** Writes [payload] on a usable session link to [target]; false when there is none (or it just died). */
    private suspend fun sendOnSession(target: TorEndpoint, payload: ByteArray): Boolean {
        repeat(config.value.sessionSendAttempts) {
            val link = synchronized(lock) { sessionLinkLocked(target) } ?: return false
            if (sendOnLink(link, payload)) return true
        }
        throw TransportException.TorException.SessionClosed("Tor session to ${target.onionAddress} closed mid-send")
    }

    private suspend fun sendOnLink(link: Link?, payload: ByteArray): Boolean {
        if (link == null || link.closed) return false
        return try {
            writeRecord(link, TorStreamRecordType.DATA, payload)
            link.lastData = TimeSource.Monotonic.markNow()
            requestAnswer(link)
            true
        } catch (e: TransportException.TorException.SessionClosed) {
            false
        }
    }

    /**
     * Asks the far end to answer, once per burst: Tor won't say if it vanished, and silence
     * after we asked is the quickest evidence there is. Without an answer the link closes after
     * `sessionResponseTimeout`.
     */
    private suspend fun requestAnswer(link: Link) {
        if (link.unansweredSince != null) return
        link.unansweredSince = TimeSource.Monotonic.markNow()
        writeRecord(link, TorStreamRecordType.ECHO)
    }

    /** Writes one record; a failed or stalled write closes the link and throws [TransportException.TorException.SessionClosed]. */
    private suspend fun writeRecord(link: Link, type: TorStreamRecordType, payload: ByteArray = ByteArray(0)) {
        val timeout = config.value.sessionWriteTimeout
        val written = try {
            link.writeLock.withLock {
                if (link.closed) return@withLock false
                withTimeoutOrNull(timeout) {
                    writeTorStreamRecord(link.duplex.output, type, payload)
                    link.duplex.output.flush()
                    true
                } ?: false
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
        if (!written) {
            closeLink(link, "write failed")
            throw TransportException.TorException.SessionClosed("Tor stream write failed")
        }
        link.lastSent = TimeSource.Monotonic.markNow()
    }

    private fun closeLink(link: Link, reason: String) {
        val endpoint = synchronized(lock) {
            if (link.closed) return
            link.closed = true
            links.remove(link.id)
            link.sessionKey
        }
        link.accepted.completeExceptionally(TransportException.TorException.SessionClosed(reason))
        link.duplex.close()
        link.job?.cancel()
        if (endpoint != null) synchronized(lock) { refreshStateLocked(endpoint, reason) }
        AppLog.debug(
            component = LogComponent.TOR_TRANSPORT,
            event = LogEvent.SESSION_STATE_CHANGED,
            message = "Tor stream closed",
            fields = mapOf(
                "remote" to link.remote.onionAddress,
                "outbound" to link.outbound,
                "link" to link.id.value,
                "reason" to reason,
            ),
        )
    }

    // ---- states --------------------------------------------------------------------------

    /** CONNECTED while a usable link exists; otherwise a CONNECTED state becomes CLOSED. */
    private fun refreshStateLocked(endpoint: TorEndpoint, reasonIfDown: String?) {
        if (!started) return
        val link = sessionLinkLocked(endpoint)
        if (link != null) {
            setStateLocked(endpoint, SessionPhase.CONNECTED, null, link.id)
        } else if (_sessionStates.value[endpoint]?.phase == SessionPhase.CONNECTED) {
            setStateLocked(endpoint, SessionPhase.CLOSED, reasonIfDown)
        }
    }

    private fun markDialFailed(target: TorEndpoint, reason: String, error: Exception) {
        synchronized(lock) {
            dialFailures[target] = error
            if (sessionLinkLocked(target) == null) {
                val lookupMayBeStale = (error as? TransportException.TorException)?.lookupMayBeStale == true
                setStateLocked(target, SessionPhase.FAILED, reason, lookupMayBeStale = lookupMayBeStale)
            }
        }
        AppLog.debug(
            component = LogComponent.TOR_TRANSPORT,
            event = LogEvent.SESSION_FAILED,
            message = "Tor session dial failed",
            fields = mapOf("target" to target.onionAddress, "reason" to reason),
        )
    }

    private fun setStateLocked(
        endpoint: TorEndpoint,
        phase: SessionPhase,
        reason: String?,
        link: TorLinkId? = null,
        lookupMayBeStale: Boolean = false,
    ) {
        if (!started) return
        val current = _sessionStates.value[endpoint]
        val state = TorSessionState(
            endpoint, phase, reason, connection = link?.value ?: current?.connection ?: 0, lookupMayBeStale,
        )
        if (state != current) _sessionStates.value += endpoint to state
    }

    private suspend fun emitEnvelope(source: TorEndpoint, payload: ByteArray, link: TorLinkId?) {
        val envelope = runCatching { BinaryEnvelope.decode(payload) }.getOrElse { error ->
            AppLog.warn(
                component = LogComponent.TOR_TRANSPORT,
                event = LogEvent.ENVELOPE_DECODE_FAILED,
                message = "Failed to decode inbound Tor envelope",
                fields = mapOf(
                    "source" to source.onionAddress,
                    "sourcePort" to source.port,
                    "error" to error.toString(),
                ),
            )
            return
        }
        incomingFlow.emit(TorIncomingEnvelope(source = source, envelope = envelope, link = link))
        AppLog.debug(
            component = LogComponent.TOR_TRANSPORT,
            event = LogEvent.INBOUND_ENVELOPE_RECEIVED,
            message = "Received inbound Tor envelope",
            fields = mapOf(
                "packetType" to envelope.packetType.name,
                "source" to source.onionAddress,
                "link" to link?.value,
            ),
        )
    }
}
