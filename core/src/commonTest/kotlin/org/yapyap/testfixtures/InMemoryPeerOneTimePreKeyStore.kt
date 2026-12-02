package org.yapyap.testfixtures

import org.yapyap.crypto.e2ee.session.OpkOffer
import org.yapyap.crypto.store.PeerOneTimePreKeyStore
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.identity.OneTimePreKeyId

/** In-memory [PeerOneTimePreKeyStore]: the latest offer per peer, kept (marked taken) once taken. */
internal class InMemoryPeerOneTimePreKeyStore : PeerOneTimePreKeyStore {
    private class Row(val offer: OpkOffer, var taken: Boolean)

    private val offers = linkedMapOf<PeerId, Row>()

    /** Number of [store] calls. */
    var storeCount: Int = 0
        private set

    /** The peer's untaken offer, without taking it. */
    fun peek(peerDeviceId: PeerId): OpkOffer? = offers[peerDeviceId]?.takeIf { !it.taken }?.offer

    override suspend fun latestOfferId(peerDeviceId: PeerId): OneTimePreKeyId? = offers[peerDeviceId]?.offer?.id

    override suspend fun store(peerDeviceId: PeerId, offer: OpkOffer) {
        storeCount++
        offers[peerDeviceId] = Row(offer, taken = false)
    }

    override suspend fun take(peerDeviceId: PeerId): OpkOffer? {
        val row = offers[peerDeviceId]?.takeIf { !it.taken } ?: return null
        row.taken = true
        return row.offer
    }

    override suspend fun peers(): List<PeerId> = offers.keys.toList()

    override suspend fun forget(peerDeviceId: PeerId) {
        offers.remove(peerDeviceId)
    }
}
