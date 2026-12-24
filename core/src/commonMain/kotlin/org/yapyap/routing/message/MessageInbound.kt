package org.yapyap.routing.message

import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.BinaryEnvelope
import org.yapyap.protocol.envelopes.ReadStatePayload
import org.yapyap.protocol.envelopes.SpaceOfferPayload
import org.yapyap.protocol.envelopes.SyncPayload
import org.yapyap.routing.router.InboundHandleResult

/**
 * The message service's inbound face: what the kernel's inbound pipeline delegates to it. The
 * pipeline keeps the wire obligations (dedup, protection verdicts, ACK/NACK); the service owns
 * what the packets mean.
 */
internal interface MessageInbound {
    /** A typing indicator from [source]. Account resolution and idle-timeout are upstream. */
    suspend fun onTyping(source: PeerId, roomId: RoomId, intervalMillis: Int)

    /**
     * A space offer from [sourceDevice]: the orchestrator's intake is consulted synchronously and its
     * verdict is the disposition — processed → ACK, not ready → silent DEFER, no intake on this node →
     * DECLINED. An unplaceable sender's offer is processed by dropping it.
     */
    suspend fun onSpaceOffer(offer: SpaceOfferPayload.Offer, sourceDevice: PeerId): InboundHandleResult

    /**
     * Read state from [sourceDevice]: stored through the orchestrator's intake → ACK. From a device of another account,
     * or on a node without an intake → DECLINED.
     */
    suspend fun onReadState(state: ReadStatePayload, sourceDevice: PeerId): InboundHandleResult

    /**
     * A pull-path request from [sourceDevice]: the orchestrator is consulted synchronously and
     * its answer is the disposition — served → ACK plus the reply, nothing → DECLINED (design §8:
     * a sync request is processed when its reply is served).
     */
    suspend fun onSyncRequested(
        request: SyncPayload.Request,
        sourceDevice: PeerId,
    ): InboundHandleResult

    /**
     * [forward], a message relayed for another device (our envelope to its final target): stored as a relay copy within
     * the message share of the relay pledge → ACK; larger than the whole share → DECLINED.
     */
    suspend fun onRelayCopy(forward: BinaryEnvelope): InboundHandleResult
}
