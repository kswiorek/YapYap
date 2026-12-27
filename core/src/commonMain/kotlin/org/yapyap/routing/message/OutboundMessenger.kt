package org.yapyap.routing.message

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.protection.ProtectionDisposition
import org.yapyap.protection.ProtectionException
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.PacketType
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.BinaryEnvelope
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.MessageHeader
import org.yapyap.protocol.envelopes.MessagePayload
import org.yapyap.protocol.envelopes.ReadStatePayload
import org.yapyap.protocol.envelopes.SessionRestartPayload
import org.yapyap.protocol.envelopes.SpaceOfferPayload
import org.yapyap.routing.link.LinkKeeper
import org.yapyap.routing.outbound.OutboxProcessor
import org.yapyap.routing.push.PushWakes
import org.yapyap.routing.router.AccountPushReport
import org.yapyap.routing.router.Audience
import org.yapyap.routing.router.PeerSendOutcome
import org.yapyap.routing.router.RoutingContext
import org.yapyap.routing.store.OutboxTag
import org.yapyap.routing.store.PushWakeMark
import org.yapyap.routing.store.RelayBackup
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration

internal class OutboundMessenger(
    private val ctx: RoutingContext,
    private val outboxProcessor: OutboxProcessor,
    private val webRtcLinks: LinkKeeper,
    private val pushWakes: PushWakes,
) {
    suspend fun sendMessage(
        target: AccountId,
        payload: DagPayload,
        audience: Audience,
        wakePhones: Boolean,
    ): AccountPushReport =
        pushToAccount(target, payload, OutboxTag.Message(payload.messageId), audience, wakePhones)

    /** Pushes a space offer through the same outbox path as a message, untagged: nobody waits for its outcome. */
    suspend fun sendSpaceOffer(
        target: AccountId,
        offer: SpaceOfferPayload.Offer,
    ): AccountPushReport = pushToAccount(target, offer, tag = null, Audience.USERS, wakePhones = false)

    /** The account's other devices that a user works on. */
    suspend fun ownDevices(): List<PeerId> =
        ctx.devices.getAllPeerDevicesForAccount(ctx.localIdentity.getLocalAccountId(), Audience.USERS)
            .filter { it != ctx.localDeviceId }

    /**
     * Each device gets it on its own: a failure for one is logged there and doesn't hold the others back. Untagged:
     * nobody waits for its outcome.
     */
    suspend fun sendReadState(state: ReadStatePayload, linkedOnly: Boolean): Boolean {
        val (targets, others) = ownDevices().partition { !linkedOnly || ctx.peerLinks.linksOf(it).isNotEmpty() }
        targets.forEach { sendToPeer(it, state, tag = null, supplementRelays = true, wake = false) }
        return others.isEmpty()
    }

    /**
     * Brings [peer] our new crypto session with it. Relays hold it too: the peer can't send us anything we open until
     * it has arrived.
     */
    suspend fun sendSessionRestart(peer: PeerId) {
        if (!ctx.devices.isKnownNonBanned(peer)) return
        sendToPeer(peer, SessionRestartPayload(), tag = null, supplementRelays = true, wake = false)
    }

    private suspend fun pushToAccount(
        target: AccountId,
        payload: MessagePayload,
        tag: OutboxTag?,
        audience: Audience,
        wakePhones: Boolean,
    ): AccountPushReport {
        val peers = ctx.devices.getAllPeerDevicesForAccount(target, audience)
            .filter { it != ctx.localDeviceId }   // skip originating device only
        if (peers.isEmpty()) {
            if (target == ctx.localIdentity.getLocalAccountId()) {
                // Own account, no other devices: the steady state for single-device
                // users — the pull path converges own devices regardless. Quiet by
                // design, never a failure.
                AppLog.debug(
                    component = LogComponent.ROUTER,
                    event = LogEvent.MESSAGE_NO_PEERS,
                    message = "Own account has no other devices; delivery falls back to sync pull",
                    fields = mapOf("targetAccountId" to target),
                )
            } else {
                AppLog.warn(
                    component = LogComponent.ROUTER,
                    event = LogEvent.MESSAGE_NO_PEERS,
                    message = "No peer devices found for target account",
                    fields = mapOf("targetAccountId" to target),
                )
            }
            return AccountPushReport(
                devicesTotal = 0,
                devicesQueued = 0,
                devicesDeferred = 0,
                devicesFailed = 0,
            )
        }

        val outcomes = coroutineScope {
            peers.map { peer ->
                async {
                    sendToPeer(
                        target = peer,
                        payload = payload,
                        tag = tag,
                        supplementRelays = true,
                        wake = wakePhones,
                    ).also {
                        // No row to carry the wake: it is owed in memory, and the woken phone pulls the message.
                        if (wakePhones && it is PeerSendOutcome.Deferred && tag is OutboxTag.Message) {
                            pushWakes.messageDeferred(peer, tag.messageId)
                        }
                    }
                }
            }.awaitAll()
        }
        return aggregateSendResults(outcomes)
    }

    private fun aggregateSendResults(outcomes: List<PeerSendOutcome>): AccountPushReport {
        val queued = outcomes.count { it is PeerSendOutcome.Queued }
        val deferred = outcomes.count { it is PeerSendOutcome.Deferred }
        val failed = outcomes.count { it is PeerSendOutcome.PermanentFailure }
        val relaysDeposited = outcomes.sumOf { (it as? PeerSendOutcome.Queued)?.relaysDeposited ?: 0 }
        if (relaysDeposited > 0) {
            // Router-internal delivery mechanism: diagnostics only, never a destination count.
            AppLog.debug(
                component = LogComponent.ROUTER,
                event = LogEvent.OUTBOX_MESSAGE_QUEUED,
                message = "Relay deposits enqueued alongside direct delivery",
                fields = mapOf("relaysDeposited" to relaysDeposited),
            )
        }
        return AccountPushReport(
            devicesTotal = outcomes.size,
            devicesQueued = queued,
            devicesDeferred = deferred,
            devicesFailed = failed,
        )
    }

    internal suspend fun sendMessageToPeer(
        target: PeerId,
        payload: DagPayload,
        supplementRelays: Boolean = true,
    ): PeerSendOutcome =
        sendToPeer(target, payload, OutboxTag.Message(payload.messageId), supplementRelays, wake = false)

    private suspend fun sendToPeer(
        target: PeerId,
        payload: MessagePayload,
        tag: OutboxTag?,
        supplementRelays: Boolean,
        wake: Boolean,
    ): PeerSendOutcome {
        // Knock the WebRTC keeper even when protection below fails: a deferred message still
        // benefits from a session that is opening while its crypto session lands. The knock is
        // not a request — the keeper's target gate decides whether the peer is surely online and
        // worth an expensive open.
        webRtcLinks.nudge()

        val binaryEnvelope = try {
            buildEnvelope(target, payload)
        } catch (e: CancellationException) {
            throw e
        } catch (e: ProtectionException) {
            return outboundResultForProtectionFailure(target, e)
        }

        if (binaryEnvelope.encode().size.toLong() > ctx.transportLimits.maxRoutableBytes) {
            AppLog.warn(
                component = LogComponent.ROUTER,
                event = LogEvent.SIZE_EXCEEDED,
                message = "Message envelope size exceeds maximum",
                fields = mapOf(
                    "size" to binaryEnvelope.encode().size,
                )
            )
            return PeerSendOutcome.PermanentFailure
        }

        // Single dispatch path: enqueue due immediately; the RetryLoop owns dispatch and
        // attempt recording. (The old direct-dispatch path and its finally-recordSendAttempt
        // are gone — transport selection happens in the outbox loop, per attempt.)
        val nextRetryAt = ctx.clock.now()
        outboxProcessor.enqueueAndWake(
            binaryEnvelope,
            nextRetryAt,
            relayBackup = if (supplementRelays) RelayBackup.PENDING else RelayBackup.NONE,
            pushWake = if (wake && ctx.devices.getPushTarget(target) != null) PushWakeMark.WANTED else PushWakeMark.NONE,
            tag = tag,
        )
        AppLog.debug(
            component = LogComponent.ROUTER,
            event = LogEvent.OUTBOX_MESSAGE_QUEUED,
            message = "Queued outbound message in outbox",
            fields = mapOf(
                "packetId" to binaryEnvelope.packetId,
                "target" to target,
                "nextRetryAt" to nextRetryAt,
            ),
        )

        // With an open link the message goes direct and relays carry nothing unless it goes
        // unacknowledged (the outbox backs it up then). With none, back it up now: relays hold
        // a copy and forward it once the recipient surfaces, sender online or not.
        val relaysDeposited = if (supplementRelays && ctx.peerLinks.linksOf(target).isEmpty()) {
            outboxProcessor.backUpToRelays(binaryEnvelope, reason = "no link")
        } else {
            0
        }
        return PeerSendOutcome.Queued(relaysDeposited)
    }

    /**
     * Protects [payload] for [target] into the MESSAGE family's sealed `BinaryEnvelope`, ready
     * for the outbox. Shared by the DAG push ([sendMessageToPeer]) and the pull path's sync
     * requests, so both ride the same wire family and protection.
     */
    internal suspend fun buildEnvelope(
        target: PeerId,
        payload: MessagePayload,
        lifetime: Duration = ctx.routerConfig.value.binaryEnvelopeLifetime,
    ): BinaryEnvelope = ctx.envelope(
        packetType = PacketType.MESSAGE,
        target = target,
        routingHeader = MessageHeader(origin = ctx.localDeviceId, finalTarget = target).encode(),
        content = ctx.envelopeProtections.message.seal(payload, target),
        expiresAt = ctx.clock.now() + lifetime,
        dispositionRequested = true,
    )

    private fun outboundResultForProtectionFailure(
        target: PeerId,
        exception: ProtectionException,
    ): PeerSendOutcome {
        val fields = mapOf(
            "targetDeviceId" to target,
            "disposition" to exception.disposition.name,
            "reason" to exception.reason.name,
        )
        return when (exception.disposition) {
            ProtectionDisposition.PERMANENT -> {
                AppLog.error(
                    component = LogComponent.ROUTER,
                    event = LogEvent.ENVELOPE_PROTECTION_FAILED,
                    message = "Message protection failed",
                    fields = fields,
                    throwable = exception,
                )
                PeerSendOutcome.PermanentFailure
            }

            // No staging: the payload stays in the local DAG and delivery falls back
            // to the pull path (ping frontiers + sync). The DEFERRED failure kind tells
            // the caller (and later the GUI) the message is pending, not dead.
            ProtectionDisposition.DEFER -> {
                AppLog.warn(
                    component = LogComponent.ROUTER,
                    event = LogEvent.ENVELOPE_PROTECTION_FAILED,
                    message = "Message protection deferred; delivery falls back to sync pull",
                    fields = fields + ("error" to exception.message),
                )
                PeerSendOutcome.Deferred
            }
        }
    }
}
