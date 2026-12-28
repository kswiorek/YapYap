package org.yapyap.routing.link

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.protocol.PeerId
import org.yapyap.transport.session.SessionPhase
import org.yapyap.transport.session.SessionStatus
import org.yapyap.transport.session.SessionTransport
import kotlin.concurrent.Volatile
import kotlin.math.pow
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant

internal data class LinkKeeperConfig(
    /** Wait after the first failed open; doubles per consecutive failure. */
    val retryDelay: Duration,
    val maxRetryDelay: Duration,
    /** Opens in progress at once (each may hold a transport dial for its whole budget). */
    val maxConcurrentOpens: Int,
    /** How long one open may take before it counts as failed. */
    val openTimeout: Duration,
    /** Re-check cadence when nothing else wakes the keeper (new targets, timers). */
    val recheckInterval: Duration,
    /** Each backoff varies by ± this fraction. */
    val retryJitter: Double,
    /** Shortest sleep between passes. */
    val minWait: Duration,
    /** Budgeted awaits re-issue the idempotent open at most this often (lost-signaling safety net). */
    val reopenCadence: Duration,
    /**
     * A link that dropped after being up this long is re-opened at once with its backoff
     * cleared; one that dropped sooner counts as a failed open, so a flapping peer backs off.
     */
    val stableLinkAfter: Duration,
)

/** Result of a budgeted link request ([LinkKeeper.await]). Failure reasons are logged, not returned. */
internal sealed interface SessionOutcome {
    data object Connected : SessionOutcome
    data object Timeout : SessionOutcome
}

/**
 * Keeps links open over one session transport, in the background and independently of any
 * message: opening a link is the slow part (a Tor dial, a WebRTC negotiation), so it must not
 * sit in the path of the packets that need it.
 *
 * Each peer in [targets] without a link is opened when due, in their order; a failed open backs off
 * exponentially (with jitter) up to `maxRetryDelay`. A link that drops after staying up for
 * [LinkKeeperConfig.stableLinkAfter] is re-opened at once with its backoff cleared; one that
 * drops sooner counts as one more failed open (a flapping peer backs off instead of being
 * re-opened every few seconds), and being connected does not clear failures until the link has
 * been up that long. Nothing is attempted while [ready] is false; becoming ready (e.g. the
 * network came back), [worksAgain] and [forgetFailures] clear backoff. Transport-agnostic: the transport-specific
 * reactions go in [onOpened] / [onFailed].
 *
 * The whole policy is the wiring. The router runs one instance for Tor (every active peer) and
 * one for WebRTC (only peers it is sure are online and expects traffic with — a WebRTC open
 * costs Tor signaling round-trips plus ICE). [await] is the explicit-intent door for a budgeted
 * wait (a large fetch, a call): it bypasses [targets] and backoff for that peer. Links are never
 * closed here; each transport owns its sessions' lifetime.
 */
internal class LinkKeeper(
    private val name: String,
    private val sessions: SessionTransport<PeerId>,
    private val targets: suspend () -> Collection<PeerId>,
    private val ready: Flow<Boolean>,
    private val config: StateFlow<LinkKeeperConfig>,
    /**
     * What opens depend on was just shown to work: failures from before say nothing about the peers, also those of
     * opens still under way.
     */
    private val worksAgain: Flow<*> = emptyFlow<Unit>(),
    private val clock: Clock = Clock.System,
    /** After an open we started succeeded. */
    private val onOpened: suspend (PeerId) -> Unit = {},
    /**
     * After an open we started failed, with the session's last state (null: timed out or threw).
     * May return a delay that replaces the backoff before the next attempt.
     */
    private val onFailed: suspend (PeerId, SessionStatus?) -> Duration? = { _, _ -> null },
    private val random: Random = Random.Default,
) {
    private class PeerState {
        var failures: Int = 0
        var nextAttemptAt: Instant = Instant.DISTANT_PAST
        var opening: Boolean = false

        /** When the link we last saw up came up; null while it is down or not yet seen up. */
        var connectedAt: Instant? = null

        fun clearBackoff() {
            failures = 0
            nextAttemptAt = Instant.DISTANT_PAST
        }

        fun recordFailure(wait: Duration, now: Instant) {
            failures++
            nextAttemptAt = now + wait
        }

        /** Whether the link we last saw up has stayed up for [stableLinkAfter]. */
        fun isStable(now: Instant, stableLinkAfter: Duration): Boolean {
            val upSince = connectedAt ?: return false
            return now - upSince >= stableLinkAfter
        }

        /** Notes a link we see up; failures survive until it has stayed up for [stableLinkAfter]. */
        fun seenConnected(now: Instant, stableLinkAfter: Duration) {
            if (connectedAt == null) connectedAt = now
            else if (isStable(now, stableLinkAfter)) clearBackoff()
        }
    }

    private val lock = Mutex()
    private val peers = mutableMapOf<PeerId, PeerState>()
    private val wakeups = Channel<Unit>(Channel.CONFLATED)

    /** How often [forgetFailures] ran, so an open can tell whether it began before; guarded by [lock]. */
    private var timesForgotten = 0L

    @Volatile
    private var isReady = false
    private var job: Job? = null

    fun runIn(scope: CoroutineScope): Job {
        val keeperJob = scope.launch {
            launch {
                ready.distinctUntilChanged().collect { nowReady ->
                    isReady = nowReady
                    if (nowReady) forgetFailures()
                }
            }
            launch {
                worksAgain.collect { forgetFailures() }
            }
            launch {
                // A link that was stable is re-opened promptly; one that flapped backs off.
                // One collector for both edges, so a link's up is always handled before its drop.
                var connected = emptySet<PeerId>()
                sessions.sessionStates.collect { states ->
                    val up = states.filterValues { it.phase == SessionPhase.CONNECTED }.keys
                    (up - connected).forEach { peer -> linkUp(peer) }
                    (connected - up).forEach { peer -> linkDropped(peer) }
                    connected = up
                }
            }
            val permits = Semaphore(config.value.maxConcurrentOpens)
            while (isActive) {
                val nextDue = try {
                    openDue(this, permits)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppLog.warn(
                        component = LogComponent.ROUTER,
                        event = LogEvent.SESSION_FAILED,
                        message = "$name link keeper pass failed",
                        fields = mapOf("error" to e.toString()),
                    )
                    null
                }
                val recheck = config.value.recheckInterval
                val wait = nextDue?.let { (it - clock.now()).coerceIn(config.value.minWait, recheck) } ?: recheck
                withTimeoutOrNull(wait) { wakeups.receive() }
            }
        }
        job = keeperJob
        return keeperJob
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    /**
     * Opens what is due now. Any component that needed a link it did not have knocks here —
     * a due outbox entry, a candidate ask with no candidate connected, a send or typing tick
     * that wants the fast path. The only evidence is that the link was missing, so the backoff
     * schedule stays; on fresh evidence that peers are reachable, see [forgetFailures].
     */
    fun nudge() {
        wakeups.trySend(Unit)
    }

    /**
     * What failed before now says nothing any more (the network is back, the user came online): every peer is tried
     * again at once, and an open already under way gets no backoff if it fails.
     */
    suspend fun forgetFailures() {
        lock.withLock {
            timesForgotten++
            peers.values.forEach { it.clearBackoff() }
        }
        nudge()
    }

    /**
     * REQUIRED: best effort to establish a usable link to [peer] within [timeout]. Ignores
     * [targets] and the peer's backoff — the caller explicitly needs the link (a large file
     * fetch, a call), so the expensive open is worth attempting even for a peer the background
     * policy would not pick. Re-issues the idempotent open every [LinkKeeperConfig.reopenCadence]
     * as a safety net for silently lost signaling and as the rate limit after terminal states.
     * Racing the background pass is harmless: the transport's session map makes
     * [SessionTransport.openSession] idempotent.
     */
    suspend fun await(peer: PeerId, timeout: Duration): SessionOutcome {
        if (sessions.hasSession(peer)) return SessionOutcome.Connected
        val deadline = clock.now() + timeout
        while (true) {
            if (clock.now() >= deadline) return SessionOutcome.Timeout

            try {
                sessions.openSession(peer)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.warn(
                    component = LogComponent.ROUTER,
                    event = LogEvent.SESSION_FAILED,
                    message = "$name link open attempt failed while awaiting the link",
                    fields = mapOf("peerId" to peer, "error" to e.toString()),
                )
            }

            val wait = minOf(config.value.reopenCadence, (deadline - clock.now()).coerceAtLeast(Duration.ZERO))
            val connected = withTimeoutOrNull(wait) {
                sessions.sessionStatesOf(peer).first {
                    it.phase == SessionPhase.CONNECTED && sessions.hasSession(peer)
                }
            }
            if (connected != null) return SessionOutcome.Connected
        }
    }

    /** Notes when [peer]'s link came up, whoever opened it (an inbound link too). */
    private suspend fun linkUp(peer: PeerId) {
        lock.withLock {
            peers.getOrPut(peer) { PeerState() }.apply { if (connectedAt == null) connectedAt = clock.now() }
        }
    }

    private suspend fun linkDropped(peer: PeerId) {
        lock.withLock {
            val state = peers[peer] ?: return@withLock
            val now = clock.now()
            val wasStable = state.connectedAt == null || state.isStable(now, config.value.stableLinkAfter)
            state.connectedAt = null
            if (wasStable) {
                state.clearBackoff()
            } else {
                state.recordFailure(backoff(state.failures + 1), now)
            }
        }
        wakeups.trySend(Unit)
    }

    /** Starts every due open; returns when the next backed-off peer becomes due (null: none). */
    private suspend fun openDue(scope: CoroutineScope, permits: Semaphore): Instant? {
        if (!isReady) return null
        val wanted = targets().toSet()
        val now = clock.now()
        var earliest: Instant? = null
        val toOpen = lock.withLock {
            peers.keys.retainAll(wanted)
            wanted.filter { peer ->
                val state = peers.getOrPut(peer) { PeerState() }
                when {
                    state.opening -> false
                    sessions.hasSession(peer) -> {
                        state.seenConnected(now, config.value.stableLinkAfter)
                        false
                    }

                    state.nextAttemptAt > now -> {
                        earliest = earliest?.let { minOf(it, state.nextAttemptAt) } ?: state.nextAttemptAt
                        false
                    }

                    else -> {
                        state.opening = true
                        true
                    }
                }
            }
        }
        // One coroutine takes the permits, so that the peers get them in order.
        if (toOpen.isNotEmpty()) scope.launch {
            toOpen.forEach { peer ->
                permits.acquire()
                launch {
                    try {
                        open(peer)
                    } finally {
                        permits.release()
                    }
                }
            }
        }
        return earliest
    }

    private suspend fun open(peer: PeerId) {
        if (sessions.hasSession(peer)) {
            // Came up on its own meanwhile (e.g. the peer dialed us): nothing opened, nothing to report.
            lock.withLock {
                peers[peer]?.apply {
                    seenConnected(clock.now(), config.value.stableLinkAfter); opening = false
                }
            }
            return
        }
        val forgottenBefore = lock.withLock { timesForgotten }
        var outcome: SessionStatus? = null
        val connected = try {
            coroutineScope {
                // Watch before opening, so a quick outcome can't slip past; a terminal state
                // only counts once this attempt has been seen negotiating (it may be a stale one).
                var negotiating = false
                val result = async(start = CoroutineStart.UNDISPATCHED) {
                    sessions.sessionStatesOf(peer).first { state ->
                        if (state.phase == SessionPhase.NEGOTIATING) negotiating = true
                        state.phase == SessionPhase.CONNECTED || (negotiating && state.phase.isTerminal)
                    }
                }
                sessions.openSession(peer)
                outcome = withTimeoutOrNull(config.value.openTimeout) { result.await() }
                result.cancel()
                outcome?.phase == SessionPhase.CONNECTED
            }
        } catch (e: CancellationException) {
            lock.withLock { peers[peer]?.opening = false }
            throw e
        } catch (e: Exception) {
            AppLog.debug(
                component = LogComponent.ROUTER,
                event = LogEvent.SESSION_FAILED,
                message = "$name link open threw",
                fields = mapOf("peerId" to peer, "error" to e.toString()),
            )
            false
        }

        if (connected) {
            lock.withLock { peers[peer]?.apply { connectedAt = clock.now(); opening = false } }
            runCatchingNonCancellation { onOpened(peer) }
        } else {
            val override = runCatchingNonCancellation { onFailed(peer, outcome) }
            val delay = lock.withLock {
                val state = peers[peer] ?: return@withLock null
                state.opening = false
                if (timesForgotten != forgottenBefore) {
                    state.clearBackoff()
                    return@withLock Duration.ZERO
                }
                val wait = override ?: backoff(state.failures + 1)
                state.recordFailure(wait, clock.now())
                wait
            }
            AppLog.debug(
                component = LogComponent.ROUTER,
                event = LogEvent.SESSION_FAILED,
                message = "$name link open failed",
                fields = mapOf("peerId" to peer, "reason" to outcome?.reason, "retryIn" to delay),
            )
        }
        wakeups.trySend(Unit)
    }

    private fun backoff(failures: Int): Duration {
        val configSnapshot = config.value
        val exponential = configSnapshot.retryDelay * 2.0.pow((failures - 1).coerceIn(0, 30))
        val capped = minOf(exponential, configSnapshot.maxRetryDelay)
        // Jitter so peers that failed together don't all retry together.
        val jitter = configSnapshot.retryJitter
        return capped * (1.0 - jitter + random.nextDouble() * 2 * jitter)
    }

    private suspend fun <T> runCatchingNonCancellation(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        AppLog.warn(
            component = LogComponent.ROUTER,
            event = LogEvent.SESSION_FAILED,
            message = "$name link keeper callback failed",
            fields = mapOf("error" to e.toString()),
        )
        null
    }

}
