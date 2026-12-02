package org.yapyap.testfixtures

import org.yapyap.crypto.e2ee.session.OpkOffer
import org.yapyap.crypto.identity.LocalOneTimePreKey
import org.yapyap.crypto.keys.EncryptionPrivateKey
import org.yapyap.crypto.primitives.CryptoProvider
import org.yapyap.crypto.store.OneTimePreKeyStore
import org.yapyap.crypto.store.OpkStatus
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.identity.EncryptionPublicKey
import org.yapyap.protocol.identity.OneTimePreKeyId

/**
 * In-memory [OneTimePreKeyStore] with the semantics of the SQL-backed store: one reservation per
 * peer, private halves held apart from the rows (as the keyring holds them).
 */
internal class InMemoryOneTimePreKeyStore(private val crypto: CryptoProvider) : OneTimePreKeyStore {

    private class Row(
        val id: OneTimePreKeyId,
        val reservedFor: PeerId,
        val publicKey: EncryptionPublicKey,
        var status: OpkStatus,
    )

    private val rows = linkedMapOf<OneTimePreKeyId, Row>()
    private val privateHalves = mutableMapOf<OneTimePreKeyId, ByteArray>()

    /** Ids whose private half is still held. */
    val privateKeyIds: Set<OneTimePreKeyId> get() = privateHalves.keys.toSet()

    fun statusOf(id: OneTimePreKeyId): OpkStatus? = rows[id]?.status

    fun reservedIdFor(peerDeviceId: PeerId): OneTimePreKeyId? =
        rows.values.singleOrNull { it.reservedFor == peerDeviceId && it.status == OpkStatus.RESERVED }?.id

    /** Marks [id] consumed, as the session store does in the transaction that saves the session. */
    fun markConsumed(id: OneTimePreKeyId) {
        rows[id]?.takeIf { it.status == OpkStatus.RESERVED }?.status = OpkStatus.CONSUMED
    }

    /** Drops only the private half, as a lost keyring entry would. */
    fun loseKeyringHalf(id: OneTimePreKeyId) {
        privateHalves.remove(id)
    }

    /** Drops the key entirely, as if the reservation never existed. */
    fun lose(id: OneTimePreKeyId) {
        privateHalves.remove(id)
        rows.remove(id)
    }

    override suspend fun offerFor(peerDeviceId: PeerId): OpkOffer {
        rows.values.singleOrNull { it.reservedFor == peerDeviceId && it.status == OpkStatus.RESERVED }
            ?.let { return OpkOffer(it.id, it.publicKey) }
        val keyPair = crypto.generateEncryptionKeyPair()
        val id = crypto.oneTimePreKeyIdFromPublicKey(keyPair.publicKey)
        privateHalves[id] = keyPair.privateKey.bytes.copyOf()
        rows[id] = Row(id, peerDeviceId, keyPair.publicKey, OpkStatus.RESERVED)
        return OpkOffer(id, keyPair.publicKey)
    }

    override suspend fun findReserved(id: OneTimePreKeyId, peerDeviceId: PeerId): LocalOneTimePreKey? {
        val row = rows[id] ?: return null
        if (row.status != OpkStatus.RESERVED || row.reservedFor != peerDeviceId) return null
        val privateKey = privateHalves[id]
        if (privateKey == null) {
            rows.remove(id)
            return null
        }
        return LocalOneTimePreKey(id, row.publicKey, EncryptionPrivateKey(privateKey.copyOf()))
    }

    override suspend fun finishConsumed() {
        rows.values.filter { it.status == OpkStatus.CONSUMED }.forEach { delete(it.id) }
    }

    override suspend fun reservedPeers(): List<PeerId> = rows.values.map { it.reservedFor }.distinct()

    override suspend fun forgetPeer(peerDeviceId: PeerId) {
        rows.values.filter { it.reservedFor == peerDeviceId }.forEach { delete(it.id) }
    }

    override suspend fun ids(): List<OneTimePreKeyId> = rows.keys.toList()

    private fun delete(id: OneTimePreKeyId) {
        privateHalves.remove(id)
        rows.remove(id)
    }
}
