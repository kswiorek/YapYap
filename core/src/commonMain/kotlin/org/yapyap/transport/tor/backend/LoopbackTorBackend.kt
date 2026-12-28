package org.yapyap.transport.tor.backend

import io.ktor.network.selector.*
import io.ktor.network.sockets.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.protocol.TorEndpoint
import org.yapyap.transport.TransportException
import org.yapyap.transport.tor.TorIncomingFrame
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Loopback [TorBackend] for local development and GUI testing without a Tor daemon.
 *
 * Each instance binds `127.0.0.1` on an OS-assigned free port and advertises a
 * self-describing endpoint of the form `loopback-<port>.onion`. `openStream` opens a plain
 * TCP connection straight to the target's port using the same wire codec as the real
 * backend, so the full inbound path (including peer endpoint reconciliation) is exercised. No files are written, no bootstrap wait: `start()`
 * returns in milliseconds.
 *
 * Loopback is bound to the loopback interface only — traffic never leaves the host —
 * but it provides no transport-layer authenticity or anonymity. Everything above the
 * transport (signatures, E2EE) still verifies. Test/dev only: never selected by default.
 */
internal class LoopbackTorBackend(
    private val config: StateFlow<TorBackendConfig>,
    /** How long one dial of a local peer may take. */
    private val dialTimeout: Duration = 10.seconds,
) : TorBackend {

    private val incomingFlow = MutableSharedFlow<TorIncomingFrame>(
        replay = 0,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.SUSPEND,
    )
    override val incomingFrames: Flow<TorIncomingFrame> = incomingFlow.asSharedFlow()

    private val inboundStreams = Channel<TorInboundStream>(capacity = config.value.inboundStreamQueue)
    override val incomingStreams: Flow<TorInboundStream> = inboundStreams.receiveAsFlow()

    // Loopback is dialable the moment the socket binds — no descriptor dance.
    private val _publishState = MutableStateFlow(TorPublishState.PUBLISHING)
    override val publishState: StateFlow<TorPublishState> = _publishState.asStateFlow()

    private val _health = MutableStateFlow<TorHealth>(TorHealth.Stopped)
    override val health: StateFlow<TorHealth> = _health.asStateFlow()

    // No lookups to refresh: loopback dials ports directly.
    override suspend fun refreshOnionLookups(): Boolean = false

    // Nothing to recover: loopback has no daemon.
    override val recovery: StateFlow<TorRecoveryStep?> = MutableStateFlow<TorRecoveryStep?>(null).asStateFlow()

    var publishedLocalEndpoint: TorEndpoint? = null
        private set

    private var acceptSocket: ServerSocket? = null
    private var selectorManager: SelectorManager? = null
    private var scope: CoroutineScope? = null

    // Nothing worth doing early: start() returns in milliseconds.
    override fun startAhead() = Unit

    override suspend fun start(): TorEndpoint {
        check(acceptSocket == null) { "Loopback Tor backend already started" }

        // ktor's selector loop blocks its thread in select(): never on Default (several
        // loopback instances in one process would starve it).
        val selector = SelectorManager(Dispatchers.IO)
        selectorManager = selector

        val listener = aSocket(selector).tcp().bind(LOOPBACK_HOST, 0)
        acceptSocket = listener
        val port = (listener.localAddress as InetSocketAddress).port
        val endpoint = TorEndpoint("loopback-$port.onion", port)
        publishedLocalEndpoint = endpoint
        _publishState.value = TorPublishState.PUBLISHED
        _health.value = TorHealth.Ready

        val localScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scope = localScope
        localScope.launch {
            acceptInboundConnections(listener)
        }
        AppLog.info(
            component = LogComponent.TOR_BACKEND,
            event = LogEvent.STARTED,
            message = "Loopback Tor backend started",
            fields = mapOf("localEndpoint" to endpoint.onionAddress, "port" to endpoint.port),
        )
        return endpoint
    }

    /** Loopback has no Tor, so nothing is ever fetched through it. */
    override suspend fun socksPort(): Int? = null

    override suspend fun stop() {
        acceptSocket?.runCatching { close() }
        acceptSocket = null

        selectorManager?.runCatching { close() }
        selectorManager = null

        scope?.cancel()
        scope = null
        while (true) {
            val stream = inboundStreams.tryReceive().getOrNull() ?: break
            stream.duplex.close()
        }

        publishedLocalEndpoint = null
        _publishState.value = TorPublishState.PUBLISHING
        _health.value = TorHealth.Stopped
        AppLog.info(
            component = LogComponent.TOR_BACKEND,
            event = LogEvent.STOPPED,
            message = "Loopback Tor backend stopped",
        )
    }

    override suspend fun openStream(target: TorEndpoint, budget: Duration?): TorDuplex {
        val localSource = publishedLocalEndpoint ?: error("Loopback Tor backend must be started before dialing")
        val targetPort = loopbackPortFor(target)
        val selector = requireNotNull(selectorManager) { "Loopback selector manager is not initialized" }
        try {
            // Fail fast by design: a dead peer in dev should surface immediately,
            // not stall like the real backend's multi-minute SOCKS retry loop.
            return withTimeout(dialTimeout) {
                // No socket timeout: an open session is legitimately idle between keepalives.
                val socket = aSocket(selector).tcp().connect(LOOPBACK_HOST, targetPort)
                try {
                    val duplex = SocketTorDuplex(socket)
                    writeTorStreamHello(duplex.output, localSource)
                    duplex.output.flush()
                    duplex
                } catch (e: Throwable) {
                    socket.close()
                    throw e
                }
            }
        } catch (e: TimeoutCancellationException) {
            throw TransportException.LoopbackError("timed out dialing ${target.onionAddress}")
        } catch (e: CancellationException) {
            throw e
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            throw TransportException.LoopbackError("failed to dial ${target.onionAddress}: ${e.message}")
        }
    }

    private suspend fun acceptInboundConnections(listener: ServerSocket) =
        acceptConnections(listener, config.value.acceptRetryDelay) { client ->
            scope?.launch {
                handleTorConnection(
                    client,
                    TOR_MAX_PAYLOAD_BYTES,
                    incomingFlow,
                    inboundStreams,
                    backendName = "loopback",
                )
            }
        }

    companion object {
        const val LOOPBACK_HOST: String = "127.0.0.1"

        private val LOOPBACK_ADDRESS = Regex("^loopback-(\\d{1,5})\\.onion$")

        /**
         * The port embedded in the address is authoritative (it is what survives DB
         * round-trips and logs verbatim), not the [TorEndpoint.port] field.
         */
        fun loopbackPortFor(target: TorEndpoint): Int {
            val port = LOOPBACK_ADDRESS.matchEntire(target.onionAddress)?.groupValues?.get(1)?.toIntOrNull()
                ?: throw TransportException.LoopbackError("Not a loopback endpoint: ${target.onionAddress}")
            if (port !in 1..65535) {
                throw TransportException.LoopbackError("Invalid loopback port in ${target.onionAddress}")
            }
            return port
        }
    }
}
