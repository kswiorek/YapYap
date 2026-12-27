package org.yapyap.crypto.e2ee

import org.yapyap.crypto.e2ee.session.CryptoSessionRecord
import org.yapyap.crypto.e2ee.session.SessionRole
import org.yapyap.crypto.e2ee.session.SessionStatus
import org.yapyap.crypto.store.CryptoSessionCanonicalInvariant
import org.yapyap.crypto.store.CryptoSessionStore
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.identity.OneTimePreKeyId
import org.yapyap.testfixtures.InMemoryOneTimePreKeyStore
import kotlin.time.Instant

/**
 * In-memory [org.yapyap.crypto.store.CryptoSessionStore] for unit tests. A save naming a consumed
 * one-time prekey marks it consumed in [oneTimePreKeys], as the SQL-backed store does.
 */
internal class MapBackedCryptoSessionStore(
    private val oneTimePreKeys: InMemoryOneTimePreKeyStore? = null,
) : CryptoSessionStore {
    private val records = mutableMapOf<SessionKey, CryptoSessionRecord>()
    private val initiatorGenerationMarks = mutableMapOf<String, Int>()

    /** Number of [loadSessions] and [loadActiveCanonical] calls, for tests asserting a path does not read. */
    var loadCount: Int = 0
        private set

    /** Number of [save] calls. */
    var saveCount: Int = 0
        private set

    override suspend fun loadActiveCanonical(peerDeviceId: PeerId): CryptoSessionRecord? {
        loadCount++
        return records.values
            .firstOrNull {
                it.peerDeviceId == peerDeviceId &&
                        it.canonical &&
                        it.meta.status == SessionStatus.ACTIVE
            }
            ?.let { copyRecord(it) }
    }

    override suspend fun loadSessions(peerDeviceId: PeerId): List<CryptoSessionRecord> {
        loadCount++
        return records.values
            .filter { it.peerDeviceId == peerDeviceId }
            .sortedWith(compareBy({ it.meta.sessionGeneration }, { it.meta.role.name }))
            .map { copyRecord(it) }
    }

    override suspend fun save(record: CryptoSessionRecord, consumedOneTimePreKey: OneTimePreKeyId?) {
        saveCount++
        if (record.canonical && record.meta.status == SessionStatus.ACTIVE) {
            demoteOtherCanonicalSessions(
                record.peerDeviceId,
                exceptRole = record.meta.role,
                exceptGeneration = record.meta.sessionGeneration,
            )
        }
        records[sessionKey(record)] = copyRecord(record)
        consumedOneTimePreKey?.let { oneTimePreKeys?.markConsumed(it) }
        CryptoSessionCanonicalInvariant.ensure(record.peerDeviceId, this)
    }

    override suspend fun setCanonical(
        peerDeviceId: PeerId,
        role: SessionRole,
        sessionGeneration: Int,
        canonical: Boolean,
    ) {
        if (canonical) {
            demoteOtherCanonicalSessions(
                peerDeviceId,
                exceptRole = role,
                exceptGeneration = sessionGeneration,
            )
        }
        val key = SessionKey(peerDeviceId.id, role, sessionGeneration)
        val existing = records[key] ?: return
        records[key] = existing.copy(canonical = canonical)
    }

    private fun demoteOtherCanonicalSessions(
        peerDeviceId: PeerId,
        exceptRole: SessionRole,
        exceptGeneration: Int,
    ) {
        for ((key, session) in records) {
            if (session.peerDeviceId == peerDeviceId &&
                (session.meta.role != exceptRole || session.meta.sessionGeneration != exceptGeneration) &&
                session.canonical
            ) {
                records[key] = session.copy(canonical = false)
            }
        }
    }

    override suspend fun latestGeneration(peerDeviceId: PeerId, role: SessionRole): Int? =
        records.values
            .filter { it.peerDeviceId == peerDeviceId && it.meta.role == role }
            .maxOfOrNull { it.meta.sessionGeneration }

    override suspend fun nextInitiatorGeneration(peerDeviceId: PeerId): Int {
        val stored = records.values
            .filter { it.peerDeviceId == peerDeviceId }
            .maxOfOrNull { it.meta.sessionGeneration } ?: 0
        val next = maxOf(initiatorGenerationMarks[peerDeviceId.id] ?: 0, stored) + 1
        initiatorGenerationMarks[peerDeviceId.id] = next
        return next
    }

    override suspend fun raiseGenerationMark(peerDeviceId: PeerId, generation: Int) {
        initiatorGenerationMarks[peerDeviceId.id] = maxOf(initiatorGenerationMarks[peerDeviceId.id] ?: 0, generation)
    }

    override suspend fun markSuperseded(
        peerDeviceId: PeerId,
        role: SessionRole,
        sessionGeneration: Int,
        updatedAt: Instant,
    ) {
        val key = SessionKey(peerDeviceId.id, role, sessionGeneration)
        val record = records[key] ?: return
        records[key] = record.copy(
            meta = record.meta.copy(
                status = SessionStatus.SUPERSEDED,
                updatedAt = updatedAt,
            ),
        )
    }

    override suspend fun deleteSession(
        peerDeviceId: PeerId,
        role: SessionRole,
        sessionGeneration: Int,
    ) {
        records.remove(SessionKey(peerDeviceId.id, role, sessionGeneration))
    }

    override suspend fun deletePeer(peerDeviceId: PeerId) {
        records.values.removeAll { it.peerDeviceId == peerDeviceId }
        initiatorGenerationMarks.remove(peerDeviceId.id)
    }

    override suspend fun listPeerDeviceIds(): List<PeerId> =
        records.values.map { it.peerDeviceId }.distinct()

    private fun sessionKey(record: CryptoSessionRecord): SessionKey =
        SessionKey(
            peerId = record.peerDeviceId.id,
            role = record.meta.role,
            generation = record.meta.sessionGeneration,
        )

    private fun copyRecord(record: CryptoSessionRecord): CryptoSessionRecord =
        record.copy(
            ratchetState = record.ratchetState.copy(
                rootKey = record.ratchetState.rootKey.copyOf(),
                sendChainKey = record.ratchetState.sendChainKey?.copyOf(),
                recvChainKey = record.ratchetState.recvChainKey?.copyOf(),
                localDhPrivateKey = record.ratchetState.localDhPrivateKey.copyOf(),
                localDhPublicKey = record.ratchetState.localDhPublicKey.copyOf(),
                remoteDhPublicKey = record.ratchetState.remoteDhPublicKey?.copyOf(),
                skippedMessageKeys = record.ratchetState.skippedMessageKeys
                    .mapValues { (_, value) -> value.copyOf() },
            ),
            meta = record.meta.copy(
                initiatorEphemeralPrivateKey = record.meta.initiatorEphemeralPrivateKey?.copyOf(),
                initiatorEphemeralPublicKey = record.meta.initiatorEphemeralPublicKey?.copyOf(),
            ),
        )

    private data class SessionKey(
        val peerId: String,
        val role: SessionRole,
        val generation: Int,
    )
}