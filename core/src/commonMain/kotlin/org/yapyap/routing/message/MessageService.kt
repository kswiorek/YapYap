package org.yapyap.routing.message

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.SyncId
import org.yapyap.protocol.envelopes.BinaryEnvelope
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.PacketNackReason
import org.yapyap.protocol.envelopes.ReadStatePayload
import org.yapyap.protocol.envelopes.SpaceOfferPayload
import org.yapyap.protocol.envelopes.SyncPayload
import org.yapyap.routing.link.LinkKeeper
import org.yapyap.routing.message.port.ReadStateIntake
import org.yapyap.routing.message.port.SpaceOfferIntake
import org.yapyap.routing.message.port.SpaceOfferVerdict
import org.yapyap.routing.message.port.SyncPayloadProvider
import org.yapyap.routing.outbound.OutboxProcessor
import org.yapyap.routing.outbound.SystemSender
import org.yapyap.routing.policy.SyncPeerPolicy
import org.yapyap.routing.push.PushWakes
import org.yapyap.routing.router.AccountPushReport
import org.yapyap.routing.router.Audience
import org.yapyap.routing.router.InboundHandleResult
import org.yapyap.routing.router.MessageAck
import org.yapyap.routing.router.MessageCarrier
import org.yapyap.routing.router.NodeActivity
import org.yapyap.routing.router.OutboxOutcome
import org.yapyap.routing.router.OutcomeConsumer
import org.yapyap.routing.router.OutcomeMailbox
import org.yapyap.routing.router.PingFrontiers
import org.yapyap.routing.router.RelayStatus
import org.yapyap.routing.router.RouterLifecycle
import org.yapyap.routing.router.RoutingContext
import org.yapyap.routing.router.TypingIndicatorEvent
import org.yapyap.routing.store.OutboxTag
import org.yapyap.routing.store.PacketDeduplicator
import org.yapyap.routing.store.SyncAttemptStore
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

/**
 * The message concern: push (fan-out, typing, receipts) and pull (asking for and serving missing
 * history). Both directions live here because the pull path recovers messages — the same shape
 * the file service has for file push and REQUEST.
 *
 * Owns its carrier flows and its inbound face ([MessageInbound]); consumes its own outbox
 * outcomes (MESSAGE and SYNC tags) from its own mailbox.
 */
internal class MessageService(
    private val ctx: RoutingContext,
    private val lifecycle: RouterLifecycle,
    private val outboxProcessor: OutboxProcessor,
    systemSender: SystemSender,
    syncAttemptStore: SyncAttemptStore,
    private val syncProvider: SyncPayloadProvider,
    /** Null on a node that takes no offers (no runtime): its offers are declined. */
    private val spaceOffers: SpaceOfferIntake?,
    private val readStates: ReadStateIntake?,
    private val peerPolicy: SyncPeerPolicy,
    private val maxIdlePoll: StateFlow<Duration>,
    torLinkKeeper: LinkKeeper,
    webRtcLinkKeeper: LinkKeeper,
    override val frontiers: Flow<PingFrontiers>,
    private val pushWakes: PushWakes,
    packetDeduplicator: PacketDeduplicator,
) : MessageCarrier, MessageInbound, OutcomeConsumer {

    override val outcomeTags: Set<OutboxTag.Kind> = setOf(OutboxTag.Kind.MESSAGE, OutboxTag.Kind.SYNC)

    private val incomingMessageFlow = MutableSharedFlow<DagPayload>(replay = 1, extraBufferCapacity = 64)
    private val deliveryFlow = MutableSharedFlow<MessageAck>(extraBufferCapacity = 64)
    private val typingIndicatorFlow = MutableSharedFlow<TypingIndicatorEvent>(extraBufferCapacity = 64)

    private val outcomes = OutcomeMailbox()

    private val outboundMessenger = OutboundMessenger(ctx, outboxProcessor, webRtcLinkKeeper, pushWakes)
    private val typingDispatcher = TypingIndicatorDispatcher(ctx, systemSender, webRtcLinkKeeper)
    private val pullProcessor = MessagePullProcessor(
        ctx = ctx,
        attempts = syncAttemptStore,
        syncs = syncProvider,
        envelopes = outboundMessenger,
        outboxProcessor = outboxProcessor,
        peerPolicy = peerPolicy,
        maxIdlePoll = maxIdlePoll,
        linkKeeper = torLinkKeeper,
    )

    /** Whether a missing message is being asked for or waits to be ([NodeActivity.syncing]). */
    val syncing: Flow<Boolean> = pullProcessor.active

    val inboundHandler = MessageInboundHandler(ctx, incomingMessageFlow, this, packetDeduplicator)

    override val incomingMessages: Flow<DagPayload> = incomingMessageFlow.asSharedFlow()
    override val deliveries: Flow<MessageAck> = deliveryFlow.asSharedFlow()
    override val typingIndicators: Flow<TypingIndicatorEvent> = typingIndicatorFlow.asSharedFlow()

    override suspend fun sendMessage(
        target: AccountId,
        payload: DagPayload,
        audience: Audience,
        wakePhones: Boolean,
    ): AccountPushReport {
        lifecycle.requireStarted("sending messages")
        return outboundMessenger.sendMessage(target, payload, audience, wakePhones)
    }

    override suspend fun sendSpaceOffer(target: AccountId, offer: SpaceOfferPayload.Offer): AccountPushReport {
        lifecycle.requireStarted("sending space offers")
        return outboundMessenger.sendSpaceOffer(target, offer)
    }

    override val ownDeviceLinks: Flow<Unit> = ctx.peerLinks.linkUps
        .filter { it.peer in outboundMessenger.ownDevices() }
        .map { }

    override suspend fun sendReadState(state: ReadStatePayload, linkedOnly: Boolean): Boolean {
        lifecycle.requireStarted("sending read state")
        return outboundMessenger.sendReadState(state, linkedOnly)
    }

    override suspend fun sendTypingIndicator(
        targets: Collection<AccountId>,
        roomId: RoomId,
        interval: Duration,
    ) {
        lifecycle.requireStarted("sending typing indicators")
        typingDispatcher.dispatch(targets, roomId, interval)
    }

    override suspend fun startSync(syncId: SyncId, firstAttemptAt: Instant) {
        lifecycle.requireStarted("starting sync requests")
        pullProcessor.start(syncId, firstAttemptAt)
    }

    override suspend fun endSync(syncId: SyncId): Boolean = pullProcessor.end(syncId)

    override suspend fun hurrySyncs(syncIds: Collection<SyncId>) = pullProcessor.hurry(syncIds)

    override suspend fun reopenSync(syncId: SyncId, account: AccountId) {
        lifecycle.requireStarted("reopening sync requests")
        pullProcessor.reopen(syncId, account)
    }

    // --- inbound face -------------------------------------------------------------------

    override suspend fun onTyping(source: PeerId, roomId: RoomId, intervalMillis: Int) {
        val account = ctx.devices.getAccountIdForDevice(source) ?: return
        typingIndicatorFlow.emit(
            TypingIndicatorEvent(
                senderAccountId = account,
                roomId = roomId,
                interval = intervalMillis.milliseconds,
                receivedAt = ctx.clock.now(),
            ),
        )
    }

    override suspend fun onSpaceOffer(offer: SpaceOfferPayload.Offer, sourceDevice: PeerId): InboundHandleResult {
        // A device we can't place in an account is nobody's invitation: processed by dropping it.
        val sender = ctx.devices.getAccountIdForDevice(sourceDevice) ?: return InboundHandleResult.Success()
        val intake = spaceOffers ?: return InboundHandleResult.Rejected(PacketNackReason.DECLINED)
        return when (intake.receive(offer, sender)) {
            SpaceOfferVerdict.Processed -> InboundHandleResult.Success()
            SpaceOfferVerdict.NotReady -> InboundHandleResult.Deferred()
        }
    }

    override suspend fun onReadState(state: ReadStatePayload, sourceDevice: PeerId): InboundHandleResult {
        val intake = readStates ?: return InboundHandleResult.Rejected(PacketNackReason.DECLINED)
        if (ctx.devices.getAccountIdForDevice(sourceDevice) != ctx.localIdentity.getLocalAccountId()) {
            return InboundHandleResult.Rejected(PacketNackReason.DECLINED)
        }
        intake.receive(state)
        return InboundHandleResult.Success(userTraffic = false)
    }

    override suspend fun onSyncRequested(
        request: SyncPayload.Request,
        sourceDevice: PeerId,
    ): InboundHandleResult {
        val requester = ctx.devices.getAccountIdForDevice(sourceDevice)
            ?: return InboundHandleResult.Rejected(PacketNackReason.DECLINED)
        val messages = syncProvider.serveSync(request, requester, ctx.devices.getDeviceRole(sourceDevice))
        if (messages.isEmpty()) {
            // Declined (not served to this account, or nothing held): the DECLINED NACK moves the
            // requester on to its next candidate.
            return InboundHandleResult.Rejected(PacketNackReason.DECLINED)
        }
        for (message in messages) {
            // Forwarding in response to a sync request: direct only, no relay deposits needed.
            outboundMessenger.sendMessageToPeer(sourceDevice, message, supplementRelays = false)
        }
        return InboundHandleResult.Success()
    }

    override suspend fun onRelayCopy(forward: BinaryEnvelope): InboundHandleResult {
        val config = ctx.routerConfig.value
        val stored = outboxProcessor.enqueueRelayCopyAndWake(
            forward,
            nextRetryAt = ctx.clock.now() + config.ackLifetime,
            budgetBytes = config.messageRelayBudgetBytes,
        )
        return if (stored) InboundHandleResult.Success() else InboundHandleResult.Rejected(PacketNackReason.DECLINED)
    }

    override suspend fun relayStatus(): RelayStatus = outboxProcessor.relayStatus()

    private suspend fun sendSessionRestart(peer: PeerId) {
        try {
            outboundMessenger.sendSessionRestart(peer)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.warn(
                component = LogComponent.ROUTER,
                event = LogEvent.SESSION_FAILED,
                message = "New crypto session not sent to the peer; its next message brings it up again",
                fields = mapOf("peer" to peer, "error" to e.toString()),
            )
        }
    }

    // --- kernel seams -------------------------------------------------------------------

    override fun offerOutcome(outcome: OutboxOutcome) = outcomes.offer(outcome)

    override fun runIn(scope: CoroutineScope): List<Job> = listOf(
        pullProcessor.runIn(scope),
        scope.launch { ctx.envelopeProtections.message.sessionRestarts.collect { sendSessionRestart(it) } },
        outcomes.runIn(scope, LogComponent.ROUTER) { outcome ->
            when (val tag = outcome.tag) {
                is OutboxTag.Message -> if (outcome is OutboxOutcome.Acked) {
                    pushWakes.messageConfirmed(outcome.target, tag.messageId)
                    // A device we can't place in an account can't be shown as anyone's delivery.
                    val account = ctx.devices.getAccountIdForDevice(outcome.target) ?: return@runIn
                    deliveryFlow.emit(MessageAck(tag.messageId, account))
                }

                is OutboxTag.Sync -> pullProcessor.onAttemptOutcome(outcome)

                OutboxTag.Bootstrap, OutboxTag.FileRequest, is OutboxTag.FileTransfer, OutboxTag.PushWake ->
                    error("Not a message outcome: ${tag.kind}")
            }
        },
    )
}
