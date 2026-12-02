package org.yapyap.testfixtures

import org.yapyap.crypto.e2ee.session.OpkOffer
import org.yapyap.crypto.store.PeerOneTimePreKeyStore
import org.yapyap.protocol.PeerId

/** In-memory [PeerOneTimePreKeyStore]: the latest offer per peer, removed when taken. */
internal class InMemoryPeerOneTimePreKeyStore : PeerOneTimePreKeyStore {
    private val offers = linkedMapOf<PeerId, OpkOffer>()

    fun peek(peerDeviceId: PeerId): OpkOffer? = offers[peerDeviceId]

    override suspend fun store(peerDeviceId: PeerId, offer: OpkOffer) {
        offers[peerDeviceId] = offer
    }

    override suspend fun take(peerDeviceId: PeerId): OpkOffer? = offers.remove(peerDeviceId)

    override suspend fun peers(): List<PeerId> = offers.keys.toList()

    override suspend fun forget(peerDeviceId: PeerId) {
        offers.remove(peerDeviceId)
    }
}
