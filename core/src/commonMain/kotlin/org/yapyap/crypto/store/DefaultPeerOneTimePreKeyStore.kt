package org.yapyap.crypto.store

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import org.yapyap.crypto.e2ee.session.OpkOffer
import org.yapyap.persistence.YapYapDatabase
import org.yapyap.persistence.databaseDispatcher
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.identity.OneTimePreKeyId
import kotlin.time.Clock

internal class DefaultPeerOneTimePreKeyStore(
    private val database: YapYapDatabase,
    private val clock: Clock = Clock.System,
    private val dbDispatcher: CoroutineDispatcher = databaseDispatcher,
) : PeerOneTimePreKeyStore {

    private val queries get() = database.cryptoQueries

    override suspend fun latestOfferId(peerDeviceId: PeerId): OneTimePreKeyId? =
        withContext(dbDispatcher) { queries.selectPeerOneTimePreKey(peerDeviceId).executeAsOneOrNull()?.opk_id }

    override suspend fun store(peerDeviceId: PeerId, offer: OpkOffer) {
        withContext(dbDispatcher) {
            queries.upsertPeerOneTimePreKey(
                peer_device_id = peerDeviceId,
                opk_id = offer.id,
                public_key = offer.publicKey,
                received_at_epoch_seconds = clock.now(),
            )
        }
    }

    override suspend fun take(peerDeviceId: PeerId): OpkOffer? =
        withContext(dbDispatcher) {
            database.transactionWithResult {
                val row = queries.selectPeerOneTimePreKey(peerDeviceId).executeAsOneOrNull()
                    ?.takeIf { !it.taken }
                    ?: return@transactionWithResult null
                queries.markPeerOneTimePreKeyTaken(peerDeviceId)
                OpkOffer(id = row.opk_id, publicKey = row.public_key)
            }
        }

    override suspend fun peers(): List<PeerId> =
        withContext(dbDispatcher) { queries.selectPeersWithOneTimePreKeys().executeAsList() }

    override suspend fun forget(peerDeviceId: PeerId) {
        withContext(dbDispatcher) { queries.deletePeerOneTimePreKey(peerDeviceId) }
    }
}
