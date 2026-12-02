package org.yapyap.crypto.e2ee.maintenance

import kotlinx.coroutines.flow.StateFlow
import org.yapyap.crypto.e2ee.CryptoPeerLocks
import org.yapyap.crypto.e2ee.CryptoSessionConfig
import org.yapyap.crypto.e2ee.session.SessionStatus
import org.yapyap.crypto.identity.PeerKeyDirectory
import org.yapyap.crypto.identity.SignedPreKeyRotation
import org.yapyap.crypto.store.CryptoSessionStore
import org.yapyap.crypto.store.OneTimePreKeyStore
import org.yapyap.crypto.store.PeerOneTimePreKeyStore
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.PeerId
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Periodic crypto housekeeping: deletes retired signed prekeys past their grace period and the
 * private halves of consumed one-time prekeys, forgets banned peers (their sessions and one-time
 * prekeys either way end here; a ban rotates no keys, see e2ee.md "Bans and keys") and runs
 * per-peer session maintenance for everyone else.
 */
internal class CryptoMaintenance(
    private val sessionStore: CryptoSessionStore,
    private val peerDirectory: PeerKeyDirectory,
    private val signedPreKeyRotation: SignedPreKeyRotation,
    private val oneTimePreKeys: OneTimePreKeyStore,
    private val peerOneTimePreKeys: PeerOneTimePreKeyStore,
    private val sessionConfig: StateFlow<CryptoSessionConfig>,
    private val peerLocks: CryptoPeerLocks,
    private val clock: Clock = Clock.System,
) {

    suspend fun run() {
        signedPreKeyRotation.pruneRetired()
        oneTimePreKeys.finishConsumed()
        val now = clock.now()
        val sessionPeers = sessionStore.listPeerDeviceIds()
        val peers = (sessionPeers + oneTimePreKeys.reservedPeers() + peerOneTimePreKeys.peers()).distinct()
        for (peerDeviceId in peers) {
            // Under the peer's lock: an in-flight decrypt must not save a session back after the
            // sweep deleted or superseded it.
            peerLocks.withPeerLock(peerDeviceId) {
                if (peerDirectory.getDeviceStatus(peerDeviceId) == IdentityStatus.BANNED) {
                    sessionStore.deletePeer(peerDeviceId)
                    oneTimePreKeys.forgetPeer(peerDeviceId)
                    peerOneTimePreKeys.forget(peerDeviceId)
                } else if (peerDeviceId in sessionPeers) {
                    maintainPeerSessions(
                        sessionStore = sessionStore,
                        sessionConfig = sessionConfig.value,
                        peerDeviceId = peerDeviceId,
                        now = now,
                    )
                }
            }
        }
    }
}

internal suspend fun maintainPeerSessions(
    sessionStore: CryptoSessionStore,
    sessionConfig: CryptoSessionConfig,
    peerDeviceId: PeerId,
    now: Instant,
) {
    val sessions = sessionStore.loadSessions(peerDeviceId)
    val idleCutoff = now - sessionConfig.canonicalIdleSupersede
    for (record in sessions) {
        if (record.canonical &&
            record.meta.status == SessionStatus.ACTIVE &&
            record.meta.updatedAt < idleCutoff
        ) {
            sessionStore.markSuperseded(peerDeviceId, record.meta.role, record.meta.sessionGeneration, now)
        }
    }

    val supersededPruneCutoff = now - sessionConfig.supersededSessionRetention
    for (record in sessions) {
        if (record.meta.status == SessionStatus.SUPERSEDED && record.meta.updatedAt < supersededPruneCutoff) {
            sessionStore.deleteSession(peerDeviceId, record.meta.role, record.meta.sessionGeneration)
        }
    }
}
