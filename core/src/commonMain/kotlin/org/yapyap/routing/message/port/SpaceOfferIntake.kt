package org.yapyap.routing.message.port

import org.yapyap.protocol.AccountId
import org.yapyap.protocol.envelopes.SpaceOfferPayload

/**
 * Where a received space offer goes, supplied from above the router: whether to keep an offer, and
 * keeping it, are orchestrator knowledge. Called synchronously during inbound handling, and its
 * verdict *is* the wire disposition — an offer is ACKed only once it was processed (stored, or
 * decided to be ignored), never before.
 */
internal interface SpaceOfferIntake {
    /** Processes [offer] from [fromAccount], the account of the device that sent it. */
    suspend fun receive(offer: SpaceOfferPayload.Offer, fromAccount: AccountId): SpaceOfferVerdict
}

/** What [SpaceOfferIntake.receive] decided about an offer. */
internal sealed interface SpaceOfferVerdict {
    /** Stored, or deliberately ignored (unknown or banned inviter, already joined): the packet is ACKed. */
    data object Processed : SpaceOfferVerdict

    /** The intake cannot take offers yet: the packet is deferred silently and arrives again. */
    data object NotReady : SpaceOfferVerdict
}
