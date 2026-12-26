package org.yapyap.transport.session

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.mapNotNull

/**
 * Lifecycle phase of one long-lived session (a WebRTC data channel, a Tor stream) to a remote.
 * Shared by every session-capable transport so the router can reason about links without
 * knowing which transport carries them.
 */
internal enum class SessionPhase {
    /** Being set up (WebRTC offer/answer/ICE, Tor dial + stream handshake). */
    NEGOTIATING,

    /** Usable right now: an envelope sent on it leaves immediately. */
    CONNECTED,

    /** An established session ended (orderly close, idle timeout, remote gone). */
    CLOSED,

    /** Setting the session up failed. */
    FAILED;

    /** Terminal (not connected, not in progress). */
    val isTerminal: Boolean get() = this == CLOSED || this == FAILED
}

/**
 * Last-known state of one session. Contract for every implementation: [phase] is
 * [SessionPhase.CONNECTED] if and only if the transport's `hasSession` is true for that key,
 * and every close or failure lands here, so a stored state never goes stale relative to the
 * session itself. Subscribers may treat a replayed CONNECTED as ground truth.
 */
internal interface SessionStatus {
    val phase: SessionPhase

    /** Why the session is not (or no longer) connected; null when connected or unknown. */
    val reason: String?

    /**
     * Which connection carries the session: another number whenever another one does, kept by the phases after
     * `CONNECTED`. A session whose connection was replaced shows by it even where the phase looks the same.
     */
    val connection: Long
}

/**
 * A transport that keeps sessions to remotes identified by [K] (a device id for WebRTC, an
 * onion endpoint for Tor). Opening is idempotent and asynchronous: [openSession] starts (or
 * joins) the setup and returns; the outcome arrives on [sessionStates].
 */
internal interface SessionTransport<K> {
    /**
     * Per-remote last-known state, current value first. Absence means no session was ever
     * attempted with that remote (or the transport was stopped).
     */
    val sessionStates: Flow<Map<K, SessionStatus>>

    /** Current-state-then-updates for one remote (nothing until it first appears). */
    fun sessionStatesOf(key: K): Flow<SessionStatus> =
        sessionStates.mapNotNull { it[key] }.distinctUntilChanged()

    /** True iff a session to [key] is CONNECTED and can carry data immediately. */
    fun hasSession(key: K): Boolean

    /**
     * Whether the open session to [key] shows signs of having lost its peer: it may recover, but what is sent on it now
     * may be lost. Always false for a transport that ends such a session at once.
     */
    fun isInDoubt(key: K): Boolean = false

    suspend fun openSession(key: K)

    suspend fun closeSession(key: K)
}

/**
 * Emits a key each time a connection starts to carry its session (including ones already connected at collection):
 * when the session becomes CONNECTED, and when another [SessionStatus.connection] takes it over, since what went into
 * the one before may be lost.
 */
internal fun <K> Flow<Map<K, SessionStatus>>.connectedKeys(): Flow<K> = flow {
    var previous = emptyMap<K, SessionStatus>()
    collect { states ->
        val connected = states.filterValues { it.phase == SessionPhase.CONNECTED }
        connected.forEach { (key, status) ->
            if (previous[key]?.connection != status.connection) emit(key)
        }
        previous = connected
    }
}

/** Emits a key each time its session stops being CONNECTED. */
internal fun <K> Flow<Map<K, SessionStatus>>.disconnectedKeys(): Flow<K> = flow {
    var previous = emptySet<K>()
    collect { states ->
        val connected = states.filterValues { it.phase == SessionPhase.CONNECTED }.keys
        (previous - connected).forEach { emit(it) }
        previous = connected
    }
}
