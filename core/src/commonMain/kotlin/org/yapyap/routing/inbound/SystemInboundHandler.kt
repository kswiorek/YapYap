package org.yapyap.routing.inbound

import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.protocol.envelopes.BinaryEnvelope
import org.yapyap.protocol.envelopes.PacketNackReason
import org.yapyap.protocol.envelopes.SystemPayload
import org.yapyap.routing.call.CallPresenceInbound
import org.yapyap.routing.message.MessageInbound
import org.yapyap.routing.own.OwnDeviceInbound
import org.yapyap.routing.policy.NackAction
import org.yapyap.routing.policy.nackActionFor
import org.yapyap.routing.presence.ShownStatusInbound
import org.yapyap.routing.push.PushGatewayService
import org.yapyap.routing.push.WakeAnswer
import org.yapyap.routing.router.InboundHandleResult
import org.yapyap.routing.router.InboundSideEffect

/**
 * The header-only, hop-signed SYSTEM family: fire-and-forget control traffic, never an outbox row. ACK/NACK
 * dispositions, pings, log-off, typing, call presence, push wakes, own-device state and shown statuses.
 *
 * This handler sits with the kernel's inbound pipeline rather than in a service package: SYSTEM
 * is a family whose meaning the kernel owns (ACK/NACK are outbox obligations; ping/log-off are
 * availability obligations). Every branch either maps to a kernel side effect or delegates to
 * the owning service's inbound face: typing, call presence, own-device state, shown statuses, and push wakes to this
 * device's push gateway. Sync requests are sealed MESSAGE-family content (`SyncPayload.Request`) and never reach
 * this handler.
 */
internal class SystemInboundHandler(
    private val messages: MessageInbound,
    private val calls: CallPresenceInbound,
    private val pushGateway: PushGatewayService,
    private val ownDevices: OwnDeviceInbound,
    private val shownStatuses: ShownStatusInbound,
) : InboundEnvelopeHandler {
    override suspend fun handle(env: BinaryEnvelope): InboundHandleResult {
        val payload = runCatching { SystemPayload.decode(env.routingHeader) }.getOrNull() ?: run {
            AppLog.warn(
                component = LogComponent.ROUTER,
                event = LogEvent.ENVELOPE_DECODE_FAILED,
                message = "Failed to decode system header",
                fields = mapOf("error" to "decode_failed"),
            )
            return InboundHandleResult.Rejected(PacketNackReason.DECODE_FAILED)
        }

        return when (payload) {
            is SystemPayload.PacketAck -> {
                AppLog.debug(
                    component = LogComponent.ROUTER,
                    event = LogEvent.OUTBOX_ACK_RECEIVED,
                    message = "Packet acknowledged",
                    fields = mapOf(
                        "packetId" to payload.packetId,
                        "packetType" to payload.packetType,
                        "source" to env.source,
                    ),
                )
                calls.onAck(env.source, payload.packetId)
                InboundHandleResult.Success(
                    sideEffects = listOf(InboundSideEffect.OutboxDisposition(payload.packetId)),
                )
            }

            is SystemPayload.PacketNack -> when (nackActionFor(payload.reason)) {
                NackAction.REMOVE -> {
                    AppLog.info(
                        component = LogComponent.ROUTER,
                        event = LogEvent.OUTBOX_NACK_RECEIVED,
                        message = "Terminal NACK for outbox packet; stopped retrying",
                        fields = mapOf(
                            "packetId" to payload.packetId,
                            "packetType" to payload.packetType,
                            "reason" to payload.reason,
                            "source" to env.source,
                        ),
                    )
                    InboundHandleResult.Success(
                        sideEffects = listOf(
                            InboundSideEffect.OutboxDisposition(
                                payload.packetId,
                                // REMOVE is only ever decided for a recognized reason.
                                checkNotNull(payload.reason),
                            ),
                        ),
                    )
                }

                NackAction.KEEP -> {
                    AppLog.info(
                        component = LogComponent.ROUTER,
                        event = LogEvent.OUTBOX_NACK_RECEIVED,
                        message = "Healable NACK for outbox packet; keeping retry schedule",
                        fields = mapOf(
                            "packetId" to payload.packetId,
                            "packetType" to payload.packetType,
                            "reason" to payload.reason,
                            "source" to env.source,
                        ),
                    )
                    InboundHandleResult.Success()
                }
            }

            is SystemPayload.TypingIndicator -> {
                AppLog.debug(
                    component = LogComponent.ROUTER,
                    event = LogEvent.TYPING_INDICATOR_RECEIVED,
                    message = "Typing indicator received",
                    fields = mapOf(
                        "source" to env.source,
                        "roomId" to payload.roomId,
                        "intervalMillis" to payload.intervalMillis,
                    ),
                )
                messages.onTyping(env.source, payload.roomId, payload.intervalMillis)
                InboundHandleResult.Success()
            }

            is SystemPayload.Ping -> {
                AppLog.debug(
                    component = LogComponent.ROUTER,
                    event = LogEvent.PING_HANDLED,
                    message = "Received ping",
                    fields = mapOf(
                        "source" to env.source,
                        "roomPayloadCount" to payload.roomFrontiers.size,
                    ),
                )
                InboundHandleResult.Success(
                    listOf(InboundSideEffect.PeerHeartbeat(env.source, payload)),
                )
            }

            is SystemPayload.LogOff -> {
                AppLog.debug(
                    component = LogComponent.ROUTER,
                    event = LogEvent.LOG_OFF_HANDLED,
                    message = "Received log off",
                    fields = mapOf(
                        "source" to env.source,
                    )
                )

                calls.onLogOff(env.source)
                ownDevices.onOwnDeviceLogOff(env.source, sentAt = env.createdAt)
                shownStatuses.onLogOff(env.source, sentAt = env.createdAt)
                InboundHandleResult.Success(
                    listOf(InboundSideEffect.PeerOffline(env.source)),
                )
            }

            is SystemPayload.CallPresence -> {
                AppLog.debug(
                    component = LogComponent.ROUTER,
                    event = LogEvent.CALL_PRESENCE_RECEIVED,
                    message = "Call presence received",
                    fields = mapOf(
                        "source" to env.source,
                        "roomId" to payload.roomId,
                    ),
                )
                calls.onCallPresence(env.source, payload)
                InboundHandleResult.Success()
            }

            is SystemPayload.OwnDeviceState -> {
                AppLog.debug(
                    component = LogComponent.ROUTER,
                    event = LogEvent.OWN_DEVICE_STATE_RECEIVED,
                    message = "Own device state received",
                    fields = mapOf("source" to env.source, "active" to payload.active),
                )
                ownDevices.onOwnDeviceState(env.source, payload, sentAt = env.createdAt)
                InboundHandleResult.Success()
            }

            is SystemPayload.ShownStatusState -> {
                AppLog.debug(
                    component = LogComponent.ROUTER,
                    event = LogEvent.SHOWN_STATUS_RECEIVED,
                    message = "Shown status received",
                    fields = mapOf("source" to env.source, "status" to payload.status),
                )
                shownStatuses.onShownStatus(env.source, payload.status, sentAt = env.createdAt)
                InboundHandleResult.Success()
            }

            is SystemPayload.PushWake -> {
                InboundHandleResult.Later {
                    nackReasonOf(pushGateway.forward(env.source, payload.targetDeviceId, until = env.expiresAt))
                        ?.let { InboundHandleResult.Rejected(it) }
                        ?: InboundHandleResult.Success()
                }
            }
        }
    }
}

/** The NACK a provider answers with, or null for an ACK. */
private fun nackReasonOf(answer: WakeAnswer): PacketNackReason? = when (answer) {
    WakeAnswer.ACCEPTED -> null
    WakeAnswer.DECLINED -> PacketNackReason.DECLINED
    WakeAnswer.UNAVAILABLE -> PacketNackReason.UNAVAILABLE
}
