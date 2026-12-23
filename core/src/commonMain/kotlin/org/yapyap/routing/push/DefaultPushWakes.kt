package org.yapyap.routing.push

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.logging.LogLevel
import org.yapyap.logging.guarded
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PacketType
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.PacketNackReason
import org.yapyap.protocol.envelopes.SystemPayload
import org.yapyap.routing.candidate.AttemptExecutor
import org.yapyap.routing.candidate.AttemptState
import org.yapyap.routing.candidate.BuiltAttempt
import org.yapyap.routing.candidate.CandidateLedger
import org.yapyap.routing.candidate.CandidateRequestCore
import org.yapyap.routing.candidate.CandidateStrategy
import org.yapyap.routing.candidate.InMemoryCandidateLedger
import org.yapyap.routing.candidate.OutboxAttemptStrategy
import org.yapyap.routing.candidate.SuccessAction
import org.yapyap.routing.link.LinkKeeper
import org.yapyap.routing.outbound.DoubtfulDelivery
import org.yapyap.routing.outbound.OutboxProcessor
import org.yapyap.routing.policy.ReliableDevicePolicy
import org.yapyap.routing.presence.PeerAvailabilityRegistry
import org.yapyap.routing.router.Audience
import org.yapyap.routing.router.OutboxOutcome
import org.yapyap.routing.router.OutcomeConsumer
import org.yapyap.routing.router.OutcomeMailbox
import org.yapyap.routing.router.RoutingContext
import org.yapyap.routing.store.OutboxTag
import org.yapyap.routing.store.PacketOutbox
import kotlin.time.Duration
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * [PushWakes] on the candidate loop that also asks for syncs and files: the id is a phone to wake, the candidates are
 * the providers that can reach it, and an ACK means the push service accepted the push, after which the loop waits
 * for the phone.
 *
 * **When a message's wake is owed:** the outbox reports a row whose delivery looks doubtful
 * ([OutboxProcessor.doubtfulDeliveries]). With none of the account's desktops linked, the wake is owed at once;
 * otherwise only if no desktop confirms the message within `RouterConfig.pushDesktopAckWait`. The row's mark holds
 * that, so a restart goes on where it was.
 *
 * **Until when:** the phone is heard from, the message is delivered, confirmed by a desktop or expired, or the
 * ringing ends.
 *
 * **Which provider:** a linked one, the most reliable first. One that accepted a push without the phone showing up is
 * not asked again for that wake until another message comes, and comes after the others for every phone, in memory,
 * until a phone it woke shows up. This device pushes itself when it can.
 */
internal class DefaultPushWakes(
    private val ctx: RoutingContext,
    private val outbox: OutboxProcessor,
    private val rows: PacketOutbox,
    private val ownGateway: PushGatewayService,
    private val availability: PeerAvailabilityRegistry,
    linkKeeper: LinkKeeper,
    maxIdlePoll: StateFlow<Duration>,
) : PushWakes, OutcomeConsumer {

    private sealed interface Event {
        data object Started : Event
        class Doubtful(val delivery: DoubtfulDelivery) : Event
        class DesktopSilent(val packetId: Uuid, val phone: PeerId) : Event
        class Deferred(val phone: PeerId, val messageId: MessageId) : Event
        class DeferredStillOwed(val phone: PeerId, val messageId: MessageId) : Event
        class Confirmed(val device: PeerId, val messageId: MessageId) : Event
        class Ringing(val devices: Collection<PeerId>) : Event
        class RingingEnded(val devices: Collection<PeerId>) : Event
        class LinkUp(val device: PeerId) : Event
    }

    /** A wake under way. [until] ends a call's; a message's ends with what [WakeStrategy.isWanted] looks at. */
    private class Wake(var filedAt: Instant, var until: Instant) {
        /** Providers that accepted a push the phone didn't follow. */
        val withoutResult = mutableSetOf<PeerId>()
        var attempt: Uuid? = null

        /** [attempt] is under way: queued, or being made here. Its outcome comes, so until then nobody else is asked. */
        var underWay = false
    }

    private val events = Channel<Event>(Channel.UNLIMITED)
    private val outcomes = OutcomeMailbox()

    /** Guards [wakes], [deferred], [attempts] and [awaitingDesktop]. */
    private val lock = Mutex()
    private val wakes = HashMap<WakeKey, Wake>()

    /** Messages without an outbox row that a phone is owed a wake for, until they expire. */
    private val deferred = HashMap<PeerId, HashMap<MessageId, Instant>>()

    /** The attempts without an outcome yet. */
    private val attempts = HashMap<Uuid, WakeKey>()

    /** Rows whose account's desktops still have time to confirm. */
    private val awaitingDesktop = HashSet<Uuid>()

    /** Providers whose last accepted push had no result. */
    private val doubted = MutableStateFlow<Set<PeerId>>(emptySet())

    private val strategy = WakeStrategy()
    private val core = CandidateRequestCore(
        ctx = ctx,
        strategy = strategy,
        peerPolicy = ReliableDevicePolicy(ctx, availability) { doubted.value },
        executor = AttemptExecutor.Outbox(outbox, strategy),
        maxIdlePoll = maxIdlePoll,
        linkKeeper = linkKeeper,
    )
    private var scope: CoroutineScope? = null

    override val outcomeTags: Set<OutboxTag.Kind> = setOf(OutboxTag.Kind.PUSH_WAKE)

    override fun offerOutcome(outcome: OutboxOutcome) = outcomes.offer(outcome)

    override fun callRinging(devices: Collection<PeerId>) = post(Event.Ringing(devices))

    override fun callEnded(devices: Collection<PeerId>) = post(Event.RingingEnded(devices))

    override fun messageDeferred(device: PeerId, messageId: MessageId) = post(Event.Deferred(device, messageId))

    override fun messageConfirmed(device: PeerId, messageId: MessageId) = post(Event.Confirmed(device, messageId))

    private fun post(event: Event) {
        events.trySend(event)
    }

    override fun runIn(scope: CoroutineScope): List<Job> {
        this.scope = scope
        post(Event.Started)
        return listOf(
            core.runIn(scope),
            outcomes.runIn(scope, LogComponent.ROUTER) { core.onAttemptOutcome(it) },
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                ctx.peerLinks.linkUps.collect { post(Event.LinkUp(it.peer)) }
            },
            scope.launch { outbox.doubtfulDeliveries.collect { post(Event.Doubtful(it)) } },
            scope.launch {
                for (event in events) {
                    guarded(LogComponent.ROUTER, LogEvent.PUSH_WAKE_FAILED, "Push wake not handled", level = LogLevel.WARN) {
                        handle(event, scope)
                    }
                }
            },
        )
    }

    private suspend fun handle(event: Event, scope: CoroutineScope) {
        when (event) {
            Event.Started -> rows.targetsOwedWakes().forEach { file(WakeKey(it, WakeKind.MESSAGE), Instant.DISTANT_FUTURE) }
            is Event.Doubtful -> onDoubtful(event.delivery, scope)
            is Event.DesktopSilent -> {
                lock.withLock { awaitingDesktop.remove(event.packetId) }
                owe(event.packetId, event.phone)
            }

            is Event.Deferred -> onDeferred(event.phone, event.messageId, scope)
            is Event.DeferredStillOwed -> {
                val owed = lock.withLock { deferred[event.phone]?.containsKey(event.messageId) == true }
                if (owed) file(WakeKey(event.phone, WakeKind.MESSAGE), Instant.DISTANT_FUTURE)
            }

            is Event.Confirmed -> onConfirmed(event.device, event.messageId)
            is Event.Ringing -> {
                val until = ctx.clock.now() + ctx.routerConfig.value.pushWakeCallWindow
                event.devices.filter { ctx.devices.getPushTarget(it) != null }
                    .forEach { file(WakeKey(it, WakeKind.CALL), until) }
            }

            is Event.RingingEnded -> event.devices.forEach { core.forgetExternal(WakeKey(it, WakeKind.CALL)) }
            is Event.LinkUp -> onPhoneArrived(event.device)
        }
    }

    private suspend fun onDoubtful(delivery: DoubtfulDelivery, scope: CoroutineScope) {
        val phone = delivery.target
        // Its link is open and it was heard from since the send: it is awake, whatever keeps the ACK.
        val heardSince = ctx.clock.now() - ctx.routerConfig.value.relayBackupAfter
        if (ctx.peerLinks.linksOf(phone).isNotEmpty() && (availability.lastSeen(phone) ?: Instant.DISTANT_PAST) > heardSince) return
        if (linkedDesktopsOf(phone).isEmpty()) return owe(delivery.packetId, phone)
        if (!lock.withLock { awaitingDesktop.add(delivery.packetId) }) return
        scope.launch {
            delay(ctx.routerConfig.value.pushDesktopAckWait)
            post(Event.DesktopSilent(delivery.packetId, phone))
        }
    }

    private suspend fun onDeferred(phone: PeerId, messageId: MessageId, scope: CoroutineScope) {
        if (ctx.devices.getPushTarget(phone) == null) return
        val expiresAt = ctx.clock.now() + ctx.routerConfig.value.binaryEnvelopeLifetime
        lock.withLock { deferred.getOrPut(phone) { HashMap() }[messageId] = expiresAt }
        val wait = if (linkedDesktopsOf(phone).isEmpty()) Duration.ZERO else ctx.routerConfig.value.pushDesktopAckWait
        scope.launch {
            delay(wait)
            post(Event.DeferredStillOwed(phone, messageId))
        }
    }

    /** Owes the wake unless the row is gone, or a desktop confirmed its message meanwhile. */
    private suspend fun owe(packetId: Uuid, phone: PeerId) {
        if (rows.markWakeOwed(packetId)) file(WakeKey(phone, WakeKind.MESSAGE), Instant.DISTANT_FUTURE)
    }

    private suspend fun onConfirmed(device: PeerId, messageId: MessageId) {
        if (ctx.devices.getDeviceType(device) != DeviceType.DESKTOP) return
        val others = devicesOfSameAccount(device)
        rows.clearWakes(OutboxTag.Message(messageId), others)
        lock.withLock { others.forEach { deferred[it]?.remove(messageId) } }
    }

    private suspend fun linkedDesktopsOf(phone: PeerId): List<PeerId> = devicesOfSameAccount(phone).filter {
        ctx.peerLinks.linksOf(it).isNotEmpty() && ctx.devices.getDeviceType(it) == DeviceType.DESKTOP
    }

    private suspend fun devicesOfSameAccount(device: PeerId): List<PeerId> {
        val account = ctx.devices.getAccountIdForDevice(device) ?: return emptyList()
        return ctx.devices.getAllPeerDevicesForAccount(account, Audience.USERS).filter { it != device }
    }

    /** Starts waking [key]'s phone, or goes on with a wake under way: what is new may ask every provider again. */
    private suspend fun file(key: WakeKey, until: Instant) {
        val now = ctx.clock.now()
        val new = lock.withLock {
            val current = wakes[key]
            if (current == null) {
                wakes[key] = Wake(now, until)
            } else {
                current.filedAt = now
                current.until = maxOf(current.until, until)
                current.withoutResult.clear()
            }
            current == null
        }
        if (new) core.start(key, now) else core.askAgain(key)
    }

    /** [device]'s link came up. When it is a phone being woken, the provider that got it there works. */
    private suspend fun onPhoneArrived(device: PeerId) {
        for (kind in WakeKind.entries) {
            val key = WakeKey(device, kind)
            val withoutResult = lock.withLock { wakes[key]?.withoutResult?.toSet() } ?: continue
            // The push service holds a push for a phone that was off, so an earlier provider may have done it.
            val woke = strategy.waitingFor(key)?.let(::setOf) ?: withoutResult
            doubted.update { it - woke }
            core.forgetExternal(key)
        }
    }

    private inner class WakeStrategy : CandidateStrategy<WakeKey>, OutboxAttemptStrategy<WakeKey> {
        private val rowsInMemory = InMemoryCandidateLedger<WakeKey>()

        /** Whatever ends a wake drops its row, and what this class keeps for it goes too. */
        override val ledger: CandidateLedger<WakeKey> = object : CandidateLedger<WakeKey> by rowsInMemory {
            override suspend fun drop(id: WakeKey) {
                rowsInMemory.drop(id)
                val known = lock.withLock {
                    if (id.kind == WakeKind.MESSAGE) deferred.remove(id.phone)
                    wakes.remove(id) != null
                }
                // A row still waiting for its ACK may come to owe a wake again.
                if (known && id.kind == WakeKind.MESSAGE) rows.resetOwedWakes(id.phone)
            }
        }

        suspend fun waitingFor(key: WakeKey): PeerId? = rowsInMemory.waitingFor(key)

        override suspend fun candidateDevices(id: WakeKey): List<PeerId> {
            val target = ctx.devices.getPushTarget(id.phone) ?: return emptyList()
            val withoutResult = lock.withLock { wakes[id]?.withoutResult?.toSet().orEmpty() }
            return ctx.devices.getPushProviders(target).filter { it != id.phone && it !in withoutResult }
        }

        override suspend fun idsWithCandidate(device: PeerId): List<WakeKey> =
            lock.withLock { wakes.keys.toList() }.filter { device in candidateDevices(it) }

        override fun retryDelay(id: WakeKey, attempts: Int): Duration = when (id.kind) {
            WakeKind.MESSAGE -> ctx.routerConfig.value.candidateRetryDelayAfter(attempts)
            WakeKind.CALL -> ctx.routerConfig.value.pushWakeCallRetryDelay
        }

        override suspend fun isWanted(id: WakeKey): Boolean {
            val now = ctx.clock.now()
            val (filedAt, until, owedInMemory) = lock.withLock {
                val wake = wakes[id] ?: return false
                Triple(wake.filedAt, wake.until, deferred[id.phone]?.values.orEmpty().any { it > now })
            }
            if ((availability.lastSeen(id.phone) ?: Instant.DISTANT_PAST) > filedAt) return false
            return when (id.kind) {
                WakeKind.MESSAGE -> owedInMemory || rows.hasOwedWake(id.phone, now)
                WakeKind.CALL -> now < until
            }
        }

        override suspend fun buildAttempt(id: WakeKey, device: PeerId, now: Instant): BuiltAttempt? {
            val config = ctx.routerConfig.value
            val timeout = when (id.kind) {
                WakeKind.MESSAGE -> config.pushWakeMessageAttemptTimeout
                WakeKind.CALL -> config.pushWakeCallAttemptTimeout
            }
            val envelope = ctx.envelope(
                packetType = PacketType.SYSTEM,
                target = device,
                routingHeader = SystemPayload.PushWake(id.phone).encode(),
                expiresAt = now + timeout,
                dispositionRequested = true,
            )
            return if (begin(id, envelope.packetId)) BuiltAttempt(envelope, OutboxTag.PushWake) else null
        }

        override suspend fun canServeHere(id: WakeKey): Boolean =
            ownGateway.serves(id.phone) &&
                lock.withLock { wakes[id]?.withoutResult?.contains(ctx.localDeviceId) == false }

        override suspend fun serveHere(id: WakeKey) {
            val attempt = Uuid.random()
            if (!begin(id, attempt)) return
            lock.withLock { wakes[id]?.underWay = true }
            checkNotNull(scope) { "wakes are sent only while running" }.launch {
                val answer = guarded(
                    LogComponent.ROUTER,
                    LogEvent.PUSH_WAKE_FAILED,
                    "Push wake not sent by this device",
                    level = LogLevel.WARN,
                ) { ownGateway.forward(ctx.localDeviceId, id.phone) } ?: WakeAnswer.UNAVAILABLE
                core.onAttemptOutcome(outcomeOf(answer, attempt))
            }
        }

        private fun outcomeOf(answer: WakeAnswer, attempt: Uuid): OutboxOutcome {
            val reason = nackReasonOf(answer) ?: return OutboxOutcome.Acked(OutboxTag.PushWake, ctx.localDeviceId, attempt)
            return OutboxOutcome.Nacked(OutboxTag.PushWake, ctx.localDeviceId, attempt, reason)
        }

        /** False when the wake ended meanwhile. */
        private suspend fun begin(id: WakeKey, attempt: Uuid): Boolean = lock.withLock {
            val wake = wakes[id] ?: return false
            wake.attempt?.let { attempts.remove(it) }
            wake.attempt = attempt
            wake.underWay = false
            attempts[attempt] = id
            true
        }

        override suspend fun afterEnqueue(id: WakeKey, built: BuiltAttempt) =
            lock.withLock { wakes[id]?.underWay = true }

        /** Judged by the outcome, not the outbox: a request leaves that a moment before its outcome is handled here. */
        override suspend fun attemptState(id: WakeKey): AttemptState = lock.withLock {
            val wake = wakes[id]
            if (wake != null && wake.underWay && wake.attempt in attempts) AttemptState.Pending else AttemptState.None
        }

        override suspend fun resolveOutcome(outcome: OutboxOutcome): WakeKey? =
            lock.withLock { attempts.remove(outcome.packetId) }

        override suspend fun onSuccess(id: WakeKey, device: PeerId): SuccessAction {
            val config = ctx.routerConfig.value
            AppLog.debug(
                component = LogComponent.ROUTER,
                event = LogEvent.PUSH_WAKE_SENT,
                message = "Push accepted; waiting for the phone",
                fields = mapOf("phone" to id.phone, "kind" to id.kind, "provider" to device),
            )
            return SuccessAction.AwaitUntil(
                ctx.clock.now() + when (id.kind) {
                    WakeKind.MESSAGE -> config.pushWakeMessageArrivalWait
                    WakeKind.CALL -> config.pushWakeCallArrivalWait
                },
            )
        }

        override suspend fun onWaitExpired(id: WakeKey, device: PeerId) {
            lock.withLock { wakes[id]?.withoutResult?.add(device) }
            doubted.update { it + device }
        }
    }
}

/** The NACK a provider answers with, or null for an ACK. */
internal fun nackReasonOf(answer: WakeAnswer): PacketNackReason? = when (answer) {
    WakeAnswer.ACCEPTED -> null
    WakeAnswer.DECLINED -> PacketNackReason.DECLINED
    WakeAnswer.UNAVAILABLE -> PacketNackReason.UNAVAILABLE
}
