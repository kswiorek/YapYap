package org.yapyap.crypto.store

import org.yapyap.crypto.e2ee.session.OpkOffer
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.identity.OneTimePreKeyId

/**
 * The latest one-time prekey each peer device reserved for us (docs/modules/e2ee.md "One-time prekeys"),
 * kept apart from the session rows so it survives session pruning. Used once, by our next session
 * bootstrap to that peer; the record stays afterwards, marked taken, so copies of the same offer
 * still in flight are recognised.
 */
internal interface PeerOneTimePreKeyStore {
    /** Id of [peerDeviceId]'s latest offer, taken or not; null when it never sent one. */
    suspend fun latestOfferId(peerDeviceId: PeerId): OneTimePreKeyId?

    /** Keeps [offer] as [peerDeviceId]'s current (untaken) offer, replacing any earlier one. */
    suspend fun store(peerDeviceId: PeerId, offer: OpkOffer)

    /** Returns [peerDeviceId]'s untaken offer and marks it taken; null when there is none. */
    suspend fun take(peerDeviceId: PeerId): OpkOffer?

    /** Peers with a stored offer (banned-peer sweep). */
    suspend fun peers(): List<PeerId>

    suspend fun forget(peerDeviceId: PeerId)
}
