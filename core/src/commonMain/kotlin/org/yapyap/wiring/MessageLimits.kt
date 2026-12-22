package org.yapyap.wiring

import org.yapyap.crypto.e2ee.session.CryptoLimits
import org.yapyap.protocol.envelopes.BinaryEnvelope
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.MessageHeader
import org.yapyap.routing.router.TransportLimits
import org.yapyap.transport.tor.backend.TOR_MAX_PAYLOAD_BYTES
import org.yapyap.transport.webrtc.backend.WEBRTC_MAX_PAYLOAD_BYTES

/**
 * The transports' limits: protocol constants, so every size chained from them is fixed too.
 */
internal val TRANSPORT_LIMITS: TransportLimits = TransportLimits(
    torMaxPayloadBytes = TOR_MAX_PAYLOAD_BYTES,
    webRtcMaxPayloadBytes = WEBRTC_MAX_PAYLOAD_BYTES,
)

/**
 * All message-size limits, derived from the transport limits — not configurable. Each layer subtracts its own framing ([BinaryEnvelope.maxContentBytes] with the
 * [MessageHeader], 
 * [CryptoLimits.forSessionWireFrameBudget]); this only chains them and hands each consumer
 * its piece:
 *  - the router gets [transport]
 *  - crypto gets [crypto]
 *  - the messaging service gets [maxContentBytes] for the text-plus-attachments frame budget
 *  - the GUI gets [maxTextMessageBytes] for its text counter
 */
internal data class MessageLimits(
    val transport: TransportLimits,
    val crypto: CryptoLimits,
    /** Max encoded text + attachment bytes in one message before the fixed header. */
    val maxContentBytes: Int,
    /** Max text bytes the GUI may submit; capped by the u16 text prefix. */
    val maxTextMessageBytes: Int,
) {
    companion object {
        /** The limits of [TRANSPORT_LIMITS]: every node's. */
        val FIXED: MessageLimits = from(TRANSPORT_LIMITS)

        fun from(transport: TransportLimits): MessageLimits {
            // Crypto must handle anything any transport can carry → use max.
            val crypto = cryptoLimitsFor(transport.maxTransportableBytes)
            // Messages must fit through EITHER transport → use min. The fixed header (including
            // the attachment count) is reserved once; attachments are charged by encoded size.
            val maxContent = cryptoLimitsFor(transport.maxRoutableBytes).maxInnerPlaintextBytes -
                    DagPayload.Text.ENCODED_HEADER_RESERVE_BYTES
            // The text travels as a u16-length string, so it is capped at what that prefix can carry.
            val maxText = minOf(maxContent, Short.MAX_VALUE.toInt())
            return MessageLimits(transport, crypto, maxContent, maxText)
        }

        private fun cryptoLimitsFor(binaryEnvelopeBytes: Int): CryptoLimits =
            CryptoLimits.forSessionWireFrameBudget(
                BinaryEnvelope.maxContentBytes(binaryEnvelopeBytes, MessageHeader.ENCODED_BYTES),
            )
    }
}
