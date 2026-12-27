package org.yapyap.crypto.store

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import org.yapyap.crypto.e2ee.CryptoSessionException
import org.yapyap.crypto.e2ee.session.CryptoSessionMeta
import org.yapyap.crypto.e2ee.session.CryptoSessionRecord
import org.yapyap.crypto.e2ee.session.CryptoWireLimits
import org.yapyap.crypto.e2ee.session.RatchetSessionState
import org.yapyap.crypto.e2ee.session.RatchetSkippedKeyId
import org.yapyap.crypto.e2ee.session.SessionRole
import org.yapyap.crypto.e2ee.session.SessionStatus
import org.yapyap.persistence.SelectCryptoSessionsByPeerWithKeys
import org.yapyap.persistence.YapYapDatabase
import org.yapyap.persistence.databaseDispatcher
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.identity.OneTimePreKeyId
import kotlin.time.Instant

internal class DefaultCryptoSessionStore(
    private val database: YapYapDatabase,
    private val dbDispatcher: CoroutineDispatcher = databaseDispatcher,
) : CryptoSessionStore {

    private val queries get() = database.cryptoQueries

    override suspend fun loadActiveCanonical(peerDeviceId: PeerId): CryptoSessionRecord? =
        loadSessions(peerDeviceId)
            .firstOrNull { it.canonical && it.meta.status == SessionStatus.ACTIVE }

    override suspend fun loadSessions(peerDeviceId: PeerId): List<CryptoSessionRecord> =
        withContext(dbDispatcher) { loadSessionsLocked(peerDeviceId) }

    /** Must run on [dbDispatcher]. */
    private fun loadSessionsLocked(peerDeviceId: PeerId): List<CryptoSessionRecord> =
        queries.selectCryptoSessionsByPeerWithKeys(peer_device_id = peerDeviceId)
            .executeAsList()
            .toRecords(peerDeviceId)

    override suspend fun save(record: CryptoSessionRecord, consumedOneTimePreKey: OneTimePreKeyId?) {
        withContext(dbDispatcher) {
            if (record.canonical && record.meta.status == SessionStatus.ACTIVE) {
                demoteOtherCanonicalSessions(
                    record.peerDeviceId,
                    exceptRole = record.meta.role,
                    exceptGeneration = record.meta.sessionGeneration,
                )
            }
            val ratchet = record.ratchetState
            val meta = record.meta
            val sid = sessionId(record.peerDeviceId, meta.role, meta.sessionGeneration)
            require(ratchet.skippedMessageKeys.size <= CryptoWireLimits.MAX_SKIPPED_KEYS_COUNT) {
                "skipped message keys ${ratchet.skippedMessageKeys.size} exceeds max ${CryptoWireLimits.MAX_SKIPPED_KEYS_COUNT}"
            }
            database.transaction {
                queries.insertOrReplaceCryptoSession(
                    session_id = sid,
                    peer_device_id = record.peerDeviceId,
                    canonical = record.canonical,
                    session_generation = meta.sessionGeneration.toLong(),
                    root_key = ratchet.rootKey,
                    send_chain_key = ratchet.sendChainKey,
                    recv_chain_key = ratchet.recvChainKey,
                    send_message_number = ratchet.sendMessageNumber.toLong(),
                    recv_message_number = ratchet.recvMessageNumber.toLong(),
                    previous_send_chain_length = ratchet.previousSendChainLength.toLong(),
                    local_dh_private_key = ratchet.localDhPrivateKey,
                    local_dh_public_key = ratchet.localDhPublicKey,
                    remote_dh_pub_key = ratchet.remoteDhPublicKey,
                    role = meta.role,
                    x3dh_mode = meta.x3dhMode,
                    handshake_spk_id = meta.handshakeSpkId,
                    handshake_opk_id = meta.handshakeOpkId,
                    initiator_ephemeral_private_key = meta.initiatorEphemeralPrivateKey,
                    initiator_ephemeral_public_key = meta.initiatorEphemeralPublicKey,
                    status = meta.status,
                    created_at_epoch_seconds = meta.createdAt,
                    updated_at_epoch_seconds = meta.updatedAt,
                )
                consumedOneTimePreKey?.let { opkId ->
                    queries.markOneTimePreKeyConsumed(opkId)
                    // A key opens one session only: if it was not RESERVED any more, roll the
                    // session back with it.
                    if (queries.changedRows().executeAsOne() != 1L) {
                        throw CryptoSessionException.UnknownOneTimePreKey(opkId.value)
                    }
                }
                queries.deleteCryptoSessionSkippedKeysBySession(session_id = sid)
                for ((keyId, messageKey) in ratchet.skippedMessageKeys) {
                    queries.insertCryptoSessionSkippedKey(
                        session_id = sid,
                        dh_public_key = keyId.dhPublicKey,
                        message_number = keyId.messageNumber.toLong(),
                        message_key = messageKey,
                    )
                }
            }
            CryptoSessionCanonicalInvariant.ensure(record.peerDeviceId, this@DefaultCryptoSessionStore)
        }
    }

    override suspend fun setCanonical(
        peerDeviceId: PeerId,
        role: SessionRole,
        sessionGeneration: Int,
        canonical: Boolean,
    ) {
        withContext(dbDispatcher) {
            if (canonical) {
                demoteOtherCanonicalSessions(peerDeviceId, exceptRole = role, exceptGeneration = sessionGeneration)
            }
            queries.setCanonicalByPeerRoleAndGeneration(
                canonical = canonical,
                peer_device_id = peerDeviceId,
                role = role,
                session_generation = sessionGeneration.toLong(),
            )
        }
    }

    private suspend fun demoteOtherCanonicalSessions(
        peerDeviceId: PeerId,
        exceptRole: SessionRole,
        exceptGeneration: Int,
    ) {
        withContext(dbDispatcher) {
            for (session in loadSessions(peerDeviceId)) {
                if ((session.meta.role != exceptRole || session.meta.sessionGeneration != exceptGeneration) &&
                    session.canonical
                ) {
                    queries.setCanonicalByPeerRoleAndGeneration(
                        canonical = false,
                        peer_device_id = peerDeviceId,
                        role = session.meta.role,
                        session_generation = session.meta.sessionGeneration.toLong(),
                    )
                }
            }
        }
    }

    override suspend fun latestGeneration(peerDeviceId: PeerId, role: SessionRole): Int? =
        loadSessions(peerDeviceId)
            .filter { it.meta.role == role }
            .maxOfOrNull { it.meta.sessionGeneration }

    override suspend fun nextInitiatorGeneration(peerDeviceId: PeerId): Int =
        withContext(dbDispatcher) {
            database.transactionWithResult {
                val remembered = queries.selectLastInitiatorGeneration(peerDeviceId).executeAsOneOrNull() ?: 0L
                val stored = loadSessionsLocked(peerDeviceId)
                    .maxOfOrNull { it.meta.sessionGeneration.toLong() } ?: 0L
                val next = maxOf(remembered, stored) + 1
                queries.upsertLastInitiatorGeneration(peerDeviceId, next)
                next.toInt()
            }
        }

    override suspend fun raiseGenerationMark(peerDeviceId: PeerId, generation: Int) {
        withContext(dbDispatcher) {
            database.transaction {
                val remembered = queries.selectLastInitiatorGeneration(peerDeviceId).executeAsOneOrNull() ?: 0L
                if (generation > remembered) queries.upsertLastInitiatorGeneration(peerDeviceId, generation.toLong())
            }
        }
    }

    override suspend fun markSuperseded(
        peerDeviceId: PeerId,
        role: SessionRole,
        sessionGeneration: Int,
        updatedAt: Instant,
    ) {
        withContext(dbDispatcher) {
            queries.markCryptoSessionSupersededByRoleAndGeneration(
                status = SessionStatus.SUPERSEDED,
                updated_at_epoch_seconds = updatedAt,
                peer_device_id = peerDeviceId,
                role = role,
                session_generation = sessionGeneration.toLong(),
            )
        }
    }

    override suspend fun deleteSession(
        peerDeviceId: PeerId,
        role: SessionRole,
        sessionGeneration: Int,
    ) {
        withContext(dbDispatcher) {
            queries.deleteCryptoSessionByPeerRoleAndGeneration(
                peer_device_id = peerDeviceId,
                role = role,
                session_generation = sessionGeneration.toLong(),
            )
        }
    }

    override suspend fun deletePeer(peerDeviceId: PeerId) {
        withContext(dbDispatcher) {
            database.transaction {
                queries.deleteCryptoSessionsByPeer(peer_device_id = peerDeviceId)
                queries.deleteSessionGenerations(peerDeviceId)
            }
        }
    }

    override suspend fun listPeerDeviceIds(): List<PeerId> =
        withContext(dbDispatcher) {
            queries.selectDistinctPeerDeviceIds()
                .executeAsList()
        }

    private fun List<SelectCryptoSessionsByPeerWithKeys>.toRecords(peerDeviceId: PeerId): List<CryptoSessionRecord> {
        val grouped = LinkedHashMap<String, MutableList<SelectCryptoSessionsByPeerWithKeys>>()
        for (row in this) {
            grouped.getOrPut(row.session_id) { mutableListOf() }.add(row)
        }
        return grouped.values.map { it.toRecord(peerDeviceId) }
    }

    private fun List<SelectCryptoSessionsByPeerWithKeys>.toRecord(peerDeviceId: PeerId): CryptoSessionRecord {
        val first = this[0]
        val skippedMessageKeys = LinkedHashMap<RatchetSkippedKeyId, ByteArray>()
        for (row in this) {
            val messageNumber = row.skipped_message_number ?: continue
            skippedMessageKeys[RatchetSkippedKeyId(row.skipped_dh_public_key!!, messageNumber.toInt())] =
                row.skipped_message_key!!
        }
        return CryptoSessionRecord(
            peerDeviceId = peerDeviceId,
            canonical = first.canonical,
            ratchetState = RatchetSessionState(
                rootKey = first.root_key.copyOf(),
                sendChainKey = first.send_chain_key?.copyOf(),
                recvChainKey = first.recv_chain_key?.copyOf(),
                sendMessageNumber = first.send_message_number.toInt(),
                recvMessageNumber = first.recv_message_number.toInt(),
                previousSendChainLength = first.previous_send_chain_length.toInt(),
                localDhPrivateKey = first.local_dh_private_key.copyOf(),
                localDhPublicKey = first.local_dh_public_key.copyOf(),
                remoteDhPublicKey = first.remote_dh_pub_key?.copyOf(),
                skippedMessageKeys = skippedMessageKeys.mapValues { (_, value) -> value.copyOf() },
            ),
            meta = CryptoSessionMeta(
                role = first.role,
                x3dhMode = first.x3dh_mode,
                handshakeSpkId = first.handshake_spk_id,
                handshakeOpkId = first.handshake_opk_id,
                initiatorEphemeralPrivateKey = first.initiator_ephemeral_private_key?.copyOf(),
                initiatorEphemeralPublicKey = first.initiator_ephemeral_public_key?.copyOf(),
                status = first.status,
                sessionGeneration = first.session_generation.toInt(),
                createdAt = first.created_at_epoch_seconds,
                updatedAt = first.updated_at_epoch_seconds,
            ),
        )
    }

    private fun sessionId(
        peerDeviceId: PeerId,
        sessionRole: SessionRole,
        sessionGeneration: Int,
    ): String = "${peerDeviceId.id}#${sessionRole.name}#g$sessionGeneration"
}
