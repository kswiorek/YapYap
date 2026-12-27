package org.yapyap.crypto.store

import org.yapyap.crypto.e2ee.session.CryptoSessionRecord
import org.yapyap.crypto.e2ee.session.SessionRole
import org.yapyap.crypto.e2ee.session.SessionStatus
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.identity.OneTimePreKeyId
import kotlin.time.Instant

/**
 * Crypto sessions per peer device: one lane per peer, successive cryptographic sessions told apart
 * by `(role, sessionGeneration)`. At most one row per peer is canonical.
 */
internal interface CryptoSessionStore {
    /** Canonical [SessionStatus.ACTIVE] session for encrypt and session orchestration. */
    suspend fun loadActiveCanonical(peerDeviceId: PeerId): CryptoSessionRecord?

    /** Every session row held for [peerDeviceId], ordered by generation then role. */
    suspend fun loadSessions(peerDeviceId: PeerId): List<CryptoSessionRecord>

    /**
     * Saves [record]. A session bootstrapped from one of our one-time prekeys passes it as
     * [consumedOneTimePreKey]: the key is marked consumed in the same transaction, so it can never
     * open a second session nor be lost without the session it opened.
     */
    suspend fun save(record: CryptoSessionRecord, consumedOneTimePreKey: OneTimePreKeyId? = null)

    suspend fun setCanonical(
        peerDeviceId: PeerId,
        role: SessionRole,
        sessionGeneration: Int,
        canonical: Boolean,
    )

    suspend fun latestGeneration(peerDeviceId: PeerId, role: SessionRole): Int?

    /**
     * Reserves the generation for our next initiator session to [peerDeviceId]: one above every
     * generation we ever used with it, remembered across pruning so a number is never reused, and
     * above every session of the peer's we hold, so that both ends can tell which one is newer.
     */
    suspend fun nextInitiatorGeneration(peerDeviceId: PeerId): Int

    /** Makes [nextInitiatorGeneration] hand out only numbers above [generation]; never lowers it. */
    suspend fun raiseGenerationMark(peerDeviceId: PeerId, generation: Int)

    suspend fun markSuperseded(
        peerDeviceId: PeerId,
        role: SessionRole,
        sessionGeneration: Int,
        updatedAt: Instant,
    )

    suspend fun deleteSession(
        peerDeviceId: PeerId,
        role: SessionRole,
        sessionGeneration: Int,
    )

    suspend fun listPeerDeviceIds(): List<PeerId>

    /** Deletes every session row (and its skipped keys) and the generation mark held for [peerDeviceId]. */
    suspend fun deletePeer(peerDeviceId: PeerId)
}

internal object CryptoSessionCanonicalInvariant {

    suspend fun ensure(peerDeviceId: PeerId, store: CryptoSessionStore) {
        val sessions = store.loadSessions(peerDeviceId)
        val active = sessions.filter { it.meta.status == SessionStatus.ACTIVE }
        if (active.isEmpty()) {
            return
        }

        val canonicalActive = active.filter { it.canonical }
        when {
            canonicalActive.size == 1 -> return
            canonicalActive.size > 1 -> {
                val keepRole = preferredRole(canonicalActive)
                for (session in canonicalActive) {
                    if (session.meta.role != keepRole) {
                        store.setCanonical(
                            peerDeviceId,
                            session.meta.role,
                            session.meta.sessionGeneration,
                            canonical = false,
                        )
                    }
                }
            }

            else -> {
                val promoteRole = preferredRole(active)
                val promoteSession = active.first { it.meta.role == promoteRole }
                store.setCanonical(
                    peerDeviceId,
                    promoteRole,
                    promoteSession.meta.sessionGeneration,
                    canonical = true,
                )
            }
        }
    }

    private fun preferredRole(sessions: List<CryptoSessionRecord>): SessionRole {
        return sessions.firstOrNull { it.meta.role == SessionRole.INITIATOR }?.meta?.role
            ?: sessions.first().meta.role
    }
}
