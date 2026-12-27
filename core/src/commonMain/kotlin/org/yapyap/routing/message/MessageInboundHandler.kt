package org.yapyap.routing.message

import kotlinx.coroutines.flow.MutableSharedFlow
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.protection.ProtectionException
import org.yapyap.protocol.PacketType
import org.yapyap.protocol.envelopes.BinaryEnvelope
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.MessageHeader
import org.yapyap.protocol.envelopes.PacketNackReason
import org.yapyap.protocol.envelopes.ReadStatePayload
import org.yapyap.protocol.envelopes.SessionRestartPayload
import org.yapyap.protocol.envelopes.SpaceOfferPayload
import org.yapyap.protocol.envelopes.SyncPayload
import org.yapyap.routing.inbound.InboundEnvelopeHandler
import org.yapyap.routing.inbound.inboundResultForProtectionFailure
import org.yapyap.routing.inbound.logInboundProtectionFailure
import org.yapyap.routing.router.InboundHandleResult
import org.yapyap.routing.router.RoutingContext
import org.yapyap.routing.store.PacketDeduplicator
import kotlin.coroutines.cancellation.CancellationException

/**
 * The MESSAGE family's inbound face: relay transit for packets whose final target is another
 * device, and locally the content dispatch — a [DagPayload] node goes to the orchestrator's
 * pipeline, a [SpaceOfferPayload.Offer], a [ReadStatePayload] and a pull-path [SyncPayload.Request] to
 * [MessageInbound], whose answer (stored or ignored, served or declined) is the packet's disposition. The type split is
 * the guard: the DAG flow cannot carry a request.
 */
internal class MessageInboundHandler(
    private val ctx: RoutingContext,
    private val incomingMessages: MutableSharedFlow<DagPayload>,
    private val inbound: MessageInbound,
    private val packets: PacketDeduplicator,
) : InboundEnvelopeHandler {
    override suspend fun handle(env: BinaryEnvelope): InboundHandleResult {
        val header = runCatching { MessageHeader.decode(env.routingHeader) }.getOrNull() ?: run {
            AppLog.warn(
                component = LogComponent.ROUTER,
                event = LogEvent.ENVELOPE_DECODE_FAILED,
                message = "Failed to decode message header",
                fields = mapOf("error" to "decode_failed"),
            )
            return InboundHandleResult.Rejected(PacketNackReason.DECODE_FAILED)
        }
        if (header.finalTarget != ctx.localDeviceId) return relay(env, header)

        // The ratchet can't always tell a second copy: once it has moved on, the frame just doesn't open
        // (docs/modules/envelope-redesign.md §3.3).
        val contentId = ctx.envelopeProtections.hop.contentId(env.content)
        if (packets.wasOpened(contentId)) {
            AppLog.debug(
                component = LogComponent.ROUTER,
                event = LogEvent.PACKET_DUPLICATED,
                message = "Message content opened before; acknowledged",
                fields = mapOf("packetId" to env.packetId, "sourceDeviceId" to env.source),
            )
            return InboundHandleResult.Success()
        }

        val content = try {
            ctx.envelopeProtections.message.open(env.content, header.origin)
        } catch (e: CancellationException) {
            throw e
        } catch (e: ProtectionException) {
            logInboundProtectionFailure(
                message = "Failed to open message content",
                packetId = env.packetId,
                source = env.source,
                exception = e,
            )
            return inboundResultForProtectionFailure(e)
        }

        packets.markOpened(env.packetId, env.source, contentId)

        return when (content) {
            is DagPayload -> {
                incomingMessages.emit(content)
                InboundHandleResult.Success()
            }

            is SpaceOfferPayload -> when (content) {
                is SpaceOfferPayload.Offer -> inbound.onSpaceOffer(content, header.origin)

                // A type this version does not know: acknowledged and dropped (R19).
                is SpaceOfferPayload.Unknown -> InboundHandleResult.Success()
            }

            // Opening it was all it was for.
            is SessionRestartPayload -> InboundHandleResult.Success(userTraffic = false)

            is ReadStatePayload -> inbound.onReadState(content, header.origin)

            is SyncPayload -> when (content) {
                is SyncPayload.Request -> inbound.onSyncRequested(content, header.origin)
            }
        }
    }

    /**
     * Store-and-forward for another device (docs/modules/envelope-redesign.md §3.2): admitted only from
     * its origin (one hop, ever — relays never accept from relays), for a known final target. The
     * forward is our own envelope with the same header and content and the same expiry, held to the pledge.
     */
    private suspend fun relay(env: BinaryEnvelope, header: MessageHeader): InboundHandleResult {
        if (env.source != header.origin ||
            !ctx.devices.isKnownNonBanned(header.origin) ||
            ctx.devices.getDeviceStatus(header.finalTarget) == null
        ) {
            AppLog.info(
                component = LogComponent.ROUTER,
                event = LogEvent.ENVELOPE_WRONG_TARGET,
                message = "Declined relay transit: not from its origin, or for an unknown device",
                fields = mapOf(
                    "sourceDeviceId" to env.source,
                    "originDeviceId" to header.origin,
                    "finalTargetDeviceId" to header.finalTarget,
                ),
            )
            return InboundHandleResult.Rejected(PacketNackReason.DECLINED)
        }
        val forward = ctx.envelope(
            packetType = PacketType.MESSAGE,
            target = header.finalTarget,
            routingHeader = env.routingHeader,
            content = env.content,
            expiresAt = env.expiresAt,
            dispositionRequested = true,
        )
        return inbound.onRelayCopy(forward)
    }
}
