package org.yapyap.transport.tor.backend

import io.matthewnelson.kmp.file.File
import io.matthewnelson.kmp.tor.common.api.ResourceLoader
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import org.yapyap.protocol.TorEndpoint
import org.yapyap.transport.tor.TorIncomingFrame
import kotlin.time.Duration

internal interface TorBackend {
    /**
     * One-shot frames from older builds (one frame per connection, see
     * [TOR_TRANSPORT_FRAME_MAGIC]). Receive-only: this build dials streams.
     */
    val incomingFrames: Flow<TorIncomingFrame>

    /**
     * Accepted session streams (see [TOR_STREAM_MAGIC]); the collector owns each one and
     * must close it. Single consumer: streams nobody takes are closed by the backend.
     */
    val incomingStreams: Flow<TorInboundStream>

    /**
     * Whether our own onion is dialable yet. Starts PUBLISHING on every start
     * (Tor re-uploads the descriptor per boot); latches PUBLISHED on the first
     * matching `HS_DESC UPLOADED`, DEGRADED past the publish budget.
     */
    val publishState: StateFlow<TorPublishState>

    /**
     * Daemon health: bootstrap progress (with Tor's own reason when it is stuck)
     * and network liveness once bootstrapped. [TorHealth.Stopped] outside start/stop.
     */
    val health: StateFlow<TorHealth>

    /**
     * The recovery step the backend's supervisor is working through when Tor is
     * stuck while the network is fine; null when healthy (or not supervised).
     */
    val recovery: StateFlow<TorRecoveryStep?>

    /**
     * Begins what [start] does in the background and returns at once, so that Tor connects while the caller still does
     * work that needs no network (opening the database). [start] then waits for the rest of it. Does nothing on a device
     * that has no onion yet: it has never run a node, and may not run one now. If [start] will not follow, call [stop].
     */
    fun startAhead()

    /**
     * Launches the daemon and adds our onion, then returns its endpoint. Does not
     * wait for bootstrap: progress is reported through [health], and dials made
     * before bootstrap completes fail like any other transient Tor error.
     */
    suspend fun start(): TorEndpoint

    suspend fun stop()

    /**
     * Dials [target] and writes the stream hello, returning the open connection. Retries
     * transient Tor failures within [budget], never beyond `TorBackendConfig.socksRetryTimeout`
     * (null: that configured budget). The returned stream has no socket read timeout: idle
     * detection is the caller's (keepalives).
     */
    suspend fun openStream(target: TorEndpoint, budget: Duration? = null): TorDuplex

    /**
     * Drops Tor's cached onion lookups (descriptors and remembered "not found"
     * misses) so the next dial to any onion fetches afresh. Global and therefore
     * throttled; true only when a refresh actually happened now.
     */
    suspend fun refreshOnionLookups(): Boolean

    /**
     * The local port of Tor's SOCKS listener, for a clearnet fetch through Tor (the network policy, docs/modules/updates.md
     * §2.3); null while Tor has none open (stopped, network disabled) or never will (loopback). Read it per fetch:
     * Tor moves the listener when it re-enables the network.
     */
    suspend fun socksPort(): Int?
}

internal expect fun createResourceLoader(resourceDir: File): ResourceLoader.Tor

/** [directory], which exists, by a path that Tor can open on this system. */
internal expect fun torDirectory(directory: File): File