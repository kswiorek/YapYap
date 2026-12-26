package org.yapyap.transport.tor.backend

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge

/** What showed that others can reach our onion. */
internal enum class ReachabilityProof {
    /** We dialed it ourselves and our listener answered. */
    SELF_DIAL,

    /** A peer opened a stream to it. */
    PEER_STREAM,
}

/**
 * Waits for the first proof: [selfDial] succeeds, or a new peer stream arrives, which took the same way in. A self-dial
 * can hang for minutes on Tor's own client state while peers get through. Null when [selfDial] gives up first (returns
 * false). Only streams that arrive during the call count: an earlier one says nothing about the network we have now.
 */
internal suspend fun awaitReachabilityProof(
    peerStreams: Flow<Unit>,
    selfDial: suspend () -> Boolean,
): ReachabilityProof? =
    merge<ReachabilityProof?>(
        peerStreams.map { ReachabilityProof.PEER_STREAM },
        flow { emit(if (selfDial()) ReachabilityProof.SELF_DIAL else null) },
    ).first()
