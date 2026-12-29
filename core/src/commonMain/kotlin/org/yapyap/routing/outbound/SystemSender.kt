package org.yapyap.routing.outbound

import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.protocol.PacketType
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.BinaryEnvelope
import org.yapyap.protocol.envelopes.PacketNackReason
import org.yapyap.protocol.envelopes.SystemPayload
import org.yapyap.routing.policy.OutboundPolicy
import org.yapyap.routing.router.RouterTransport
import org.yapyap.routing.router.RoutingContext
import org.yapyap.routing.store.PacketDeduplicator
import org.yapyap.transport.tor.TorLinkId
import kotlin.uuid.Uuid

internal class SystemSender(
    private val ctx: RoutingContext,
    private val transportPolicy: OutboundPolicy,
    private val dispatcher: EnvelopeDispatcher,
    private val packetDeduplicator: PacketDeduplicator,
) {
    suspend fun sendDispositionForDuplicate(
        inbound: BinaryEnvelope,
        transport: RouterTransport,
        nackReason: PacketNackReason?,
        endpointOverride: TorEndpoint? = null,
        torReplyLink: TorLinkId? = null,
    ) {
        if (nackReason == null) {
            sendAck(inbound.packetId, inbound.source, inbound.packetType, transport, endpointOverride, torReplyLink)
        } else {
            sendNack(
                inbound.packetId,
                inbound.source,
                inbound.packetType,
                nackReason,
                transport,
                endpointOverride = endpointOverride,
                persistReason = false,
                torReplyLink = torReplyLink,
            )
        }
    }

    /**
     * @param endpointOverride out-of-band endpoint for sources with no local devices row
     *   (bootstrap ACKs/NACKs back to a newcomer/recovering device) — the transport-proven
     *   inbound endpoint, sent to verbatim instead of the DB lookup.
     * @param torReplyLink the Tor stream the acknowledged packet arrived on: answered on it
     *   while it is open, so the reply needs no dial of its own.
     */
    suspend fun sendAck(
        packetId: Uuid,
        source: PeerId,
        packetType: PacketType,
        transport: RouterTransport,
        endpointOverride: TorEndpoint? = null,
        torReplyLink: TorLinkId? = null,
    ) {
        val ackPayload = SystemPayload.PacketAck(
            packetId,
            packetType,
        )
        sendSystemEnvelope(ackPayload, source, transport, endpointOverride, torReplyLink)
        AppLog.info(
            LogComponent.ROUTER,
            LogEvent.ACK_SENT,
            "ACK sent for packet $packetId",
            mapOf(
                "packetId" to packetId,
                "packetType" to packetType,
                "source" to source,
                "transport" to transport,
            ),
        )
    }

    suspend fun sendNack(
        packetId: Uuid,
        source: PeerId,
        packetType: PacketType,
        reason: PacketNackReason,
        transport: RouterTransport,
        endpointOverride: TorEndpoint? = null,
        persistReason: Boolean = true,
        reasonText: String? = null,
        torReplyLink: TorLinkId? = null,
    ) {
        if (persistReason) {
            packetDeduplicator.markNacked(packetId, source, reason)
        }
        val ackPayload = SystemPayload.PacketNack(
            packetId,
            packetType,
            reason,
            reasonText = reasonText,
        )
        sendSystemEnvelope(ackPayload, source, transport, endpointOverride, torReplyLink)
        AppLog.info(
            LogComponent.ROUTER,
            LogEvent.NACK_SENT,
            "NACK sent for packet $packetId",
            mapOf(
                "packetId" to packetId,
                "packetType" to packetType,
                "source" to source,
                "transport" to transport,
                "reason" to reason,
            ),
        )
    }

    /**
     * Sends a fire-and-forget typing indicator over the preferred open link. Peers with no link
     * are silently skipped (no dial, no outbox persistence): an indicator that has to
     * wait for a connection would be stale by the time it arrives.
     */
    suspend fun sendTypingIndicator(
        target: PeerId,
        payload: SystemPayload.TypingIndicator,
    ) {
        val transport = transportPolicy.resolve(target, ctx.peerLinks.linksToSendOn(target), retries = 0).transport ?: return
        sendSystemEnvelope(payload, target, transport)
        AppLog.debug(
            component = LogComponent.ROUTER,
            event = LogEvent.TYPING_INDICATOR_SENT,
            message = "Typing indicator sent",
            fields = mapOf(
                "target" to target,
                "transport" to transport,
                "roomId" to payload.roomId,
                "intervalMillis" to payload.intervalMillis,
            ),
        )
    }

    /**
     * Sends call presence over the preferred open link, like [sendTypingIndicator]: a peer with no
     * link is skipped, never dialed or parked (the link-up snapshot catches it up later). With [confirmAs] the peer is
     * asked to ACK it, and the ACK names that id; nothing is resent without one.
     */
    suspend fun sendCallPresence(
        target: PeerId,
        payload: SystemPayload.CallPresence,
        confirmAs: Uuid? = null,
    ) {
        val transport = transportPolicy.resolve(target, ctx.peerLinks.linksToSendOn(target), retries = 0).transport ?: return
        sendSystemEnvelope(payload, target, transport, confirmAs = confirmAs)
        AppLog.debug(
            component = LogComponent.ROUTER,
            event = LogEvent.CALL_PRESENCE_SENT,
            message = "Call presence sent",
            fields = mapOf(
                "target" to target,
                "transport" to transport,
                "roomId" to payload.roomId,
            ),
        )
    }

    suspend fun sendPing(
        target: PeerId,
        payload: SystemPayload.Ping,
    ) {

        sendSystemEnvelope(payload, target, transportFor(target))
        AppLog.debug(
            component = LogComponent.ROUTER,
            event = LogEvent.PING_SENT,
            message = "Ping sent",
            fields = mapOf(
                "target" to target,
            ),
        )
    }

    suspend fun sendLogOff(
        target: PeerId,
    ) {

        sendSystemEnvelope(SystemPayload.LogOff, target, transportFor(target))
    }

    /**
     * The preferred open link to [target]; with none, Tor dials a stream on demand. Fire-and-
     * forget system traffic is never parked waiting for a link.
     */
    private fun transportFor(target: PeerId): RouterTransport =
        transportPolicy.resolve(target, ctx.peerLinks.linksToSendOn(target), retries = 0).transport ?: RouterTransport.TOR

    /** Tells [target], another device of this account, [payload] over the preferred open link, like [sendCallPresence]. */
    suspend fun sendOwnDeviceState(target: PeerId, payload: SystemPayload.OwnDeviceState) {
        val transport = transportPolicy.resolve(target, ctx.peerLinks.linksToSendOn(target), retries = 0).transport ?: return
        sendSystemEnvelope(payload, target, transport)
        AppLog.debug(
            component = LogComponent.ROUTER,
            event = LogEvent.OWN_DEVICE_STATE_SENT,
            message = "Own device state sent",
            fields = mapOf("target" to target, "transport" to transport, "active" to payload.active),
        )
    }

    /** Tells [target], a device of another account, [payload] over the preferred open link, like [sendCallPresence]. */
    suspend fun sendShownStatus(target: PeerId, payload: SystemPayload.ShownStatusState) {
        val transport = transportPolicy.resolve(target, ctx.peerLinks.linksToSendOn(target), retries = 0).transport ?: return
        sendSystemEnvelope(payload, target, transport)
        AppLog.debug(
            component = LogComponent.ROUTER,
            event = LogEvent.SHOWN_STATUS_SENT,
            message = "Shown status sent",
            fields = mapOf("target" to target, "transport" to transport, "status" to payload.status),
        )
    }

    /** SYSTEM packets are header-only and hop-signed: the payload is the routing header. */
    private suspend fun sendSystemEnvelope(
        payload: SystemPayload,
        target: PeerId,
        transport: RouterTransport,
        endpointOverride: TorEndpoint? = null,
        torReplyLink: TorLinkId? = null,
        confirmAs: Uuid? = null,
    ) {
        val envelope = ctx.envelope(
            packetType = PacketType.SYSTEM,
            target = target,
            routingHeader = payload.encode(),
            expiresAt = ctx.clock.now() + ctx.routerConfig.value.ackLifetime,
            dispositionRequested = confirmAs != null,
            packetId = confirmAs ?: Uuid.random(),
        )
        dispatcher.dispatch(envelope, transport, endpointOverride, torReplyLink = torReplyLink)
    }
}
