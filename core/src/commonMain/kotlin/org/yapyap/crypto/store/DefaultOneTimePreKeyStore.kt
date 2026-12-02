package org.yapyap.crypto.store

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import org.yapyap.crypto.CryptoException
import org.yapyap.crypto.e2ee.session.OpkOffer
import org.yapyap.crypto.identity.LocalOneTimePreKey
import org.yapyap.crypto.keys.EncryptionPrivateKey
import org.yapyap.crypto.keys.KeySlot
import org.yapyap.crypto.primitives.CryptoProvider
import org.yapyap.persistence.YapYapDatabase
import org.yapyap.persistence.databaseDispatcher
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.identity.OneTimePreKeyId
import kotlin.time.Clock

internal class DefaultOneTimePreKeyStore(
    private val database: YapYapDatabase,
    private val keyStore: KeyStore,
    private val crypto: CryptoProvider,
    private val clock: Clock = Clock.System,
    private val dbDispatcher: CoroutineDispatcher = databaseDispatcher,
) : OneTimePreKeyStore {

    private val queries get() = database.cryptoQueries

    override suspend fun offerFor(peerDeviceId: PeerId): OpkOffer {
        withContext(dbDispatcher) {
            queries.selectReservedOneTimePreKeyForPeer(peerDeviceId).executeAsOneOrNull()
        }?.let { return OpkOffer(it.opk_id, it.public_key) }
        val keyPair = crypto.generateEncryptionKeyPair()
        val id = crypto.oneTimePreKeyIdFromPublicKey(keyPair.publicKey)
        // Keyring first: a row never names a key that does not exist.
        keyStore.putKey(KeySlot.OneTimePreKeyPrivate(id), keyPair.privateKey.bytes)
        withContext(dbDispatcher) {
            queries.insertOneTimePreKey(
                opk_id = id,
                reserved_for = peerDeviceId,
                public_key = keyPair.publicKey,
                created_at_epoch_seconds = clock.now(),
            )
        }
        return OpkOffer(id, keyPair.publicKey)
    }

    override suspend fun findReserved(id: OneTimePreKeyId, peerDeviceId: PeerId): LocalOneTimePreKey? {
        val row = withContext(dbDispatcher) { queries.selectOneTimePreKeyById(id).executeAsOneOrNull() }
            ?: return null
        if (row.status != OpkStatus.RESERVED || row.reserved_for != peerDeviceId) return null
        return when (val lookup = keyStore.lookupKey(KeySlot.OneTimePreKeyPrivate(id))) {
            is KeyLookup.Found ->
                LocalOneTimePreKey(id = row.opk_id, publicKey = row.public_key, privateKey = EncryptionPrivateKey(lookup.key))

            KeyLookup.Absent -> {
                // A reservation whose key is gone can never open a session: drop it, so the next
                // offer reserves a fresh key and the peer abandons the handshake built on this one.
                withContext(dbDispatcher) { queries.deleteOneTimePreKey(id) }
                null
            }

            KeyLookup.Unavailable -> throw CryptoException.KeyringUnavailable("one-time prekey $id")
        }
    }

    override suspend fun finishConsumed() {
        val consumed = withContext(dbDispatcher) { queries.selectConsumedOneTimePreKeyIds().executeAsList() }
        for (id in consumed) delete(id)
    }

    override suspend fun reservedPeers(): List<PeerId> =
        withContext(dbDispatcher) { queries.selectDistinctReservedPeers().executeAsList() }

    override suspend fun forgetPeer(peerDeviceId: PeerId) {
        val ids = withContext(dbDispatcher) { queries.selectOneTimePreKeyIdsForPeer(peerDeviceId).executeAsList() }
        for (id in ids) delete(id)
    }

    override suspend fun ids(): List<OneTimePreKeyId> =
        withContext(dbDispatcher) { queries.selectAllOneTimePreKeyIds().executeAsList() }

    /**
     * Keyring entry first, then row — and the row only once the key is confirmed gone: the row is
     * the only record of the slot name (keyrings cannot be enumerated), so it stays for the next
     * sweep to retry whenever the keyring delete fails.
     */
    private suspend fun delete(id: OneTimePreKeyId) {
        if (!keyStore.deleteKey(KeySlot.OneTimePreKeyPrivate(id))) return
        withContext(dbDispatcher) { queries.deleteOneTimePreKey(id) }
    }
}
