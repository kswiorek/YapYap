package org.yapyap.crypto.store

import org.yapyap.crypto.e2ee.session.OpkOffer
import org.yapyap.protocol.PeerId

/**
 * The latest one-time prekey each peer device reserved for us (docs/e2ee.md "One-time prekeys"),
 * kept apart from the session rows so it survives session pruning. Used once, by our next session
 * bootstrap to that peer.
 */
internal interface PeerOneTimePreKeyStore {
    /** Keeps [offer] as [peerDeviceId]'s current offer, replacing any earlier one. */
    suspend fun store(peerDeviceId: PeerId, offer: OpkOffer)

    /** Removes and returns [peerDeviceId]'s offer, or null when it has none. */
    suspend fun take(peerDeviceId: PeerId): OpkOffer?

    /** Peers with a stored offer (banned-peer sweep). */
    suspend fun peers(): List<PeerId>

    suspend fun forget(peerDeviceId: PeerId)
}
