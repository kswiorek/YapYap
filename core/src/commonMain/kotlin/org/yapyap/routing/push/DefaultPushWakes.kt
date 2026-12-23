package org.yapyap.routing.push

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.logging.LogLevel
import org.yapyap.logging.guarded
import org.yapyap.protocol.AccountId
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
import org.yapyap.routing.router.NodeActivity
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
        class DesktopSilent(val delivery: DoubtfulDelivery) : Event
        class Deferred(val phone: PeerId, val messageId: MessageId) : Event
        class DeferredStillOwed(val phone: PeerId, val messageId: MessageId) : Event
        class HandedOver(val messages: Collection<MessageId>) : Event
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

        /** A provider was asked for it, or there was none to ask; false again when it is filed anew. */
        var tried = false

        /** A provider accepted, and the phone has time to show up. */
        var arriving = false

        /** It has ended, and is dropped unless it is filed again first. */
        var ended = false
    }

    private val events = Channel<Event>(Channel.UNLIMITED)

    /** How many of [events] were not handled yet. */
    private val unhandled = MutableStateFlow(0)
    private val outcomes = OutcomeMailbox()

    /** Guards [wakes], [deferred], [attempts], [awaitingDesktop], [deferredAwaitingDesktop] and [confirmed]. */
    private val lock = Mutex()

    /** Held while a wake is filed or dropped, with the marks of its rows; taken before [lock]. */
    private val filing = Mutex()
    private val wakes = HashMap<WakeKey, Wake>()

    /** Messages without an outbox row that a phone is owed a wake for, until they expire. */
    private val deferred = HashMap<PeerId, HashMap<MessageId, Instant>>()

    /** The attempts without an outcome yet. */
    private val attempts = HashMap<Uuid, WakeKey>()

    /** Rows whose account's desktops still have time to confirm. */
    private val awaitingDesktop = HashSet<Uuid>()

    /** The same for messages without a row. */
    private val deferredAwaitingDesktop = HashSet<Pair<PeerId, MessageId>>()

    private val busyFlow = MutableStateFlow(false)

    private val _unwakeableAccounts = MutableStateFlow<Set<AccountId>>(emptySet())

    /** [org.yapyap.routing.router.Presence.unwakeableAccounts]. */
    val unwakeableAccounts: StateFlow<Set<AccountId>> = _unwakeableAccounts.asStateFlow()

    /** The phones behind [unwakeableAccounts]; only the job that finds them uses it. */
    private var unwakeablePhones: Set<PeerId> = emptySet()

    /** Something [unwakeableAccounts] depends on changed. */
    private val unwakeableStale = Channel<Unit>(Channel.CONFLATED)

    /** Whether a wake waits for its first try or for a provider's answer; written with [busy]. */
    private val asking = MutableStateFlow(false)

    /** Whether a wake waits for its first try or is being tried ([NodeActivity.delivering]). */
    val busy: StateFlow<Boolean> = busyFlow.asStateFlow()

    /**
     * Messages a desktop of the account confirmed lately, until when that counts: its confirmation may come before
     * the phone's own row or deferral is there to be cleared.
     */
    private val confirmed = HashMap<Pair<AccountId, MessageId>, Instant>()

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

    override fun messagesHandedOver(messages: Collection<MessageId>) = post(Event.HandedOver(messages))

    override suspend fun awaitAsked() {
        // The flows only say when to look: a handled event may be seen here before the wake it left. That is set first,
        // so reading the values in this order never misses it.
        combine(unhandled, asking) { _, _ -> }.first { unhandled.value == 0 && !asking.value }
    }

    private fun post(event: Event) {
        unhandled.update { it + 1 }
        events.trySend(event)
    }

    override fun runIn(scope: CoroutineScope): List<Job> {
        // One job owns the pushes made here and the waits, so stopping stops them too.
        val group = SupervisorJob(scope.coroutineContext[Job])
        val groupScope = CoroutineScope(scope.coroutineContext + group)
        this.scope = groupScope
        post(Event.Started)
        return listOf(
            group,
            core.runIn(scope),
            outcomes.runIn(scope, LogComponent.ROUTER) { core.onAttemptOutcome(it) },
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                ctx.peerLinks.linkUps.collect { post(Event.LinkUp(it.peer)) }
            },
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                merge(ctx.peerLinks.linkUps, ctx.peerLinks.linkDowns).collect { unwakeableStale.trySend(Unit) }
            },
            scope.launch {
                while (true) {
                    if (messagesWait()) {
                        // Nothing signals an expired message, or a change of the providers or of the phone's target.
                        withTimeoutOrNull(ctx.routerConfig.value.unwakeableRecheck) { unwakeableStale.receive() }
                    } else {
                        unwakeableStale.receive()
                    }
                    guarded(LogComponent.ROUTER, LogEvent.PUSH_WAKE_FAILED, "Accounts nobody can wake not found", level = LogLevel.WARN) {
                        unwakeablePhones = findUnwakeablePhones()
                        _unwakeableAccounts.value = accountsOf(unwakeablePhones)
                    }
                }
            },
            scope.launch { outbox.doubtfulDeliveries.collect { post(Event.Doubtful(it)) } },
            scope.launch {
                for (event in events) {
                    guarded(LogComponent.ROUTER, LogEvent.PUSH_WAKE_FAILED, "Push wake not handled", level = LogLevel.WARN) {
                        handle(event, groupScope)
                    }
                    unhandled.update { it - 1 }
                    unwakeableStale.trySend(Unit)
                }
            },
        )
    }

    private suspend fun handle(event: Event, scope: CoroutineScope) {
        when (event) {
            Event.Started -> rows.targetsOwedWakes().forEach { file(WakeKey(it, WakeKind.MESSAGE), Instant.DISTANT_FUTURE) }
            is Event.Doubtful -> onDoubtful(event.delivery, scope)
            is Event.DesktopSilent -> {
                try {
                    if (!isAwake(event.delivery.target)) owe(event.delivery)
                } finally {
                    changing { awaitingDesktop.remove(event.delivery.packetId) }
                }
            }

            is Event.Deferred -> onDeferred(event.phone, event.messageId, scope)
            is Event.DeferredStillOwed -> {
                val awake = isAwake(event.phone)
                val owed = lock.withLock {
                    val messages = deferred[event.phone]
                    if (awake) messages?.remove(event.messageId)
                    messages?.containsKey(event.messageId) == true
                }
                try {
                    if (owed) file(WakeKey(event.phone, WakeKind.MESSAGE), Instant.DISTANT_FUTURE)
                } finally {
                    changing { deferredAwaitingDesktop.remove(event.phone to event.messageId) }
                }
            }

            is Event.HandedOver -> onHandedOver(event.messages)
            is Event.Confirmed -> onConfirmed(event.device, event.messageId)
            is Event.Ringing -> {
                val until = ctx.clock.now() + ctx.routerConfig.value.pushWakeCallWindow
                event.devices.filter { ctx.devices.getPushTarget(it) != null }
                    .forEach { file(WakeKey(it, WakeKind.CALL), until) }
            }

            is Event.RingingEnded -> event.devices.forEach { end(WakeKey(it, WakeKind.CALL)) }
            is Event.LinkUp -> onPhoneArrived(event.device)
        }
    }

    private suspend fun onDoubtful(delivery: DoubtfulDelivery, scope: CoroutineScope) {
        val phone = delivery.target
        if (isAwake(phone)) return
        if (linkedDesktopsOf(phone).isEmpty()) return owe(delivery)
        if (!changing { awaitingDesktop.add(delivery.packetId) }) return
        scope.launch {
            delay(ctx.routerConfig.value.pushDesktopAckWait)
            post(Event.DesktopSilent(delivery))
        }
    }

    private suspend fun onDeferred(phone: PeerId, messageId: MessageId, scope: CoroutineScope) {
        if (ctx.devices.getPushTarget(phone) == null || isAwake(phone) || isConfirmed(phone, messageId)) return
        val expiresAt = ctx.clock.now() + ctx.routerConfig.value.binaryEnvelopeLifetime
        changing {
            deferred.getOrPut(phone) { HashMap() }[messageId] = expiresAt
            deferredAwaitingDesktop.add(phone to messageId)
        }
        val wait = if (linkedDesktopsOf(phone).isEmpty()) Duration.ZERO else ctx.routerConfig.value.pushDesktopAckWait
        scope.launch {
            delay(wait)
            post(Event.DeferredStillOwed(phone, messageId))
        }
    }

    private suspend fun onHandedOver(messages: Collection<MessageId>) {
        val expiresAt = ctx.clock.now() + ctx.routerConfig.value.binaryEnvelopeLifetime
        for (phone in devicesOfSameAccount(ctx.localDeviceId)) {
            if (ctx.devices.getPushTarget(phone) == null || isAwake(phone)) continue
            changing { messages.forEach { deferred.getOrPut(phone) { HashMap() }[it] = expiresAt } }
            file(WakeKey(phone, WakeKind.MESSAGE), Instant.DISTANT_FUTURE)
        }
    }

    private suspend fun messagesWait(): Boolean = lock.withLock { wakes.keys.any { it.kind == WakeKind.MESSAGE } }

    /** The phones a message waits for that nobody can wake now. */
    private suspend fun findUnwakeablePhones(): Set<PeerId> {
        val waiting = lock.withLock { wakes.keys.filter { it.kind == WakeKind.MESSAGE } }
        return waiting.filter { strategy.nobodyToAsk(it, before = it.phone in unwakeablePhones) }.map { it.phone }.toSet()
    }

    /** The accounts of the [unwakeable] phones, without those that have another phone that takes pushes. */
    private suspend fun accountsOf(unwakeable: Set<PeerId>): Set<AccountId> =
        unwakeable.mapNotNull { ctx.devices.getAccountIdForDevice(it) }.toSet().filterTo(mutableSetOf()) { account ->
            ctx.devices.getAllPeerDevicesForAccount(account, Audience.USERS)
                .all { it in unwakeable || ctx.devices.getPushTarget(it) == null }
        }

    /** Runs [block] under [lock], and then sets [busy] and [asking] by what it left. */
    private suspend fun <T> changing(block: () -> T): T = lock.withLock {
        block().also {
            asking.value = wakes.values.any { !it.tried || it.attempt in attempts }
            busyFlow.value = asking.value || awaitingDesktop.isNotEmpty() || deferredAwaitingDesktop.isNotEmpty() ||
                wakes.values.any { it.arriving }
            unwakeableStale.trySend(Unit)
        }
    }

    /** [phone]'s link is open and it was heard from lately: it is awake, whatever keeps an ACK or a session. */
    private fun isAwake(phone: PeerId): Boolean {
        val heardSince = ctx.clock.now() - ctx.routerConfig.value.relayBackupAfter
        return ctx.peerLinks.linksOf(phone).isNotEmpty() && (availability.lastSeen(phone) ?: Instant.DISTANT_PAST) > heardSince
    }

    /** Owes the wake unless the row is gone, or a desktop confirmed its message meanwhile. */
    private suspend fun owe(delivery: DoubtfulDelivery) {
        val message = (delivery.tag as? OutboxTag.Message)?.messageId
        if (message != null && isConfirmed(delivery.target, message)) return
        filing.withLock {
            if (rows.markWakeOwed(delivery.packetId)) {
                fileLocked(WakeKey(delivery.target, WakeKind.MESSAGE), Instant.DISTANT_FUTURE)
            }
        }
    }

    private suspend fun onConfirmed(device: PeerId, messageId: MessageId) {
        if (ctx.devices.getDeviceType(device) != DeviceType.DESKTOP) return
        val account = ctx.devices.getAccountIdForDevice(device) ?: return
        val others = devicesOfSameAccount(device)
        rows.clearWakes(OutboxTag.Message(messageId), others)
        val now = ctx.clock.now()
        // A row turns doubtful within relayBackupAfter and then waits for the desktops.
        val until = now + ctx.routerConfig.value.relayBackupAfter + ctx.routerConfig.value.pushDesktopAckWait
        lock.withLock {
            others.forEach { deferred[it]?.remove(messageId) }
            confirmed.entries.removeAll { it.value <= now }
            confirmed[account to messageId] = until
        }
    }

    private suspend fun isConfirmed(phone: PeerId, messageId: MessageId): Boolean {
        val account = ctx.devices.getAccountIdForDevice(phone) ?: return false
        val now = ctx.clock.now()
        return lock.withLock { confirmed[account to messageId]?.let { now < it } == true }
    }

    private suspend fun linkedDesktopsOf(phone: PeerId): List<PeerId> = devicesOfSameAccount(phone).filter {
        ctx.peerLinks.linksOf(it).isNotEmpty() && ctx.devices.getDeviceType(it) == DeviceType.DESKTOP
    }

    private suspend fun devicesOfSameAccount(device: PeerId): List<PeerId> {
        val account = ctx.devices.getAccountIdForDevice(device) ?: return emptyList()
        return ctx.devices.getAllPeerDevicesForAccount(account, Audience.USERS).filter { it != device }
    }

    /** Starts waking [key]'s phone, or goes on with a wake under way: what is new may ask every provider again. */
    private suspend fun file(key: WakeKey, until: Instant) = filing.withLock { fileLocked(key, until) }

    private suspend fun fileLocked(key: WakeKey, until: Instant) {
        val now = ctx.clock.now()
        val new = changing {
            val current = wakes[key]
            if (current == null) {
                wakes[key] = Wake(now, until)
            } else {
                current.filedAt = now
                current.until = maxOf(current.until, until)
                current.withoutResult.clear()
                current.ended = false
                current.tried = false
            }
            current == null
        }
        if (new) core.start(key, now) else core.askAgain(key)
    }

    /** Ends [key]'s wake, if there is one. */
    private suspend fun end(key: WakeKey) {
        lock.withLock { wakes[key]?.ended = true }
        core.forgetExternal(key)
    }

    /** [device]'s link came up. When it is a phone being woken, the provider that got it there works. */
    private suspend fun onPhoneArrived(device: PeerId) {
        lock.withLock { deferred.remove(device) }
        for (kind in WakeKind.entries) {
            val key = WakeKey(device, kind)
            val withoutResult = lock.withLock { wakes[key]?.withoutResult?.toSet() } ?: continue
            // The push service holds a push for a phone that was off, so an earlier provider may have done it.
            val woke = strategy.waitingFor(key)?.let(::setOf) ?: withoutResult
            doubted.update { it - woke }
            end(key)
        }
    }

    private inner class WakeStrategy : CandidateStrategy<WakeKey>, OutboxAttemptStrategy<WakeKey> {
        private val rowsInMemory = InMemoryCandidateLedger<WakeKey>()

        /** Whatever ends a wake drops its row, and what this class keeps for it goes too. */
        override val ledger: CandidateLedger<WakeKey> = object : CandidateLedger<WakeKey> by rowsInMemory {
            override suspend fun drop(id: WakeKey) = filing.withLock {
                val known = changing {
                    val wake = wakes[id]
                    // Filed again since it was found to have ended.
                    if (wake != null && !wake.ended) return@changing null
                    if (id.kind == WakeKind.MESSAGE) deferred.remove(id.phone)
                    wake?.attempt?.let { attempts.remove(it) }
                    wakes.remove(id) != null
                } ?: return@withLock
                rowsInMemory.drop(id)
                // A row still waiting for its ACK may come to owe a wake again.
                if (known && id.kind == WakeKind.MESSAGE) rows.resetOwedWakes(id.phone)
            }

            override suspend fun recordAttempt(id: WakeKey, nextAttemptAt: Instant) {
                rowsInMemory.recordAttempt(id, nextAttemptAt)
                changing {
                    val wake = wakes[id] ?: return@changing
                    wake.tried = true
                    // A request that couldn't be queued has no outcome to come.
                    if (!wake.underWay) wake.attempt?.let { attempts.remove(it) }
                }
            }

            override suspend fun addDeclined(id: WakeKey, device: PeerId) {
                rowsInMemory.addDeclined(id, device)
                unwakeableStale.trySend(Unit)
            }

            override suspend fun setWaiting(id: WakeKey, device: PeerId, until: Instant) {
                rowsInMemory.setWaiting(id, device, until)
                // Looked at when the wait ends, not when the backoff does.
                rowsInMemory.postpone(id, until)
                changing { wakes[id]?.arriving = true }
                core.wake()
            }

            override suspend fun clearWaiting(id: WakeKey) {
                rowsInMemory.clearWaiting(id)
                changing { wakes[id]?.arriving = false }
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
            val filedAt = lock.withLock { wakes[id]?.filedAt } ?: return false
            if (hasPoint(id)) return true
            // Unless it was filed again while this was being decided.
            return lock.withLock { wakes[id]?.let { it.ended = it.filedAt == filedAt; !it.ended } == true }
        }

        /**
         * Whether [id] still has a point and was tried, but no provider that can reach the phone is linked or all that
         * are have declined. One that took a push without the phone showing up counts as able to: the phone may be off.
         * While a provider is still to answer, the answer is the one of [before], so that a further message to the same
         * phone changes nothing by itself.
         */
        suspend fun nobodyToAsk(id: WakeKey, before: Boolean): Boolean {
            val (mayArrive, asking) = lock.withLock {
                val wake = wakes[id] ?: return false
                (wake.arriving || wake.withoutResult.isNotEmpty()) to (!wake.tried || wake.attempt in attempts)
            }
            if (mayArrive || !hasPoint(id)) return false
            if (asking) return before
            val declined = ledger.declinedDevices(id)
            if (ctx.localDeviceId !in declined && canServeHere(id)) return false
            return candidateDevices(id).none { it !in declined && ctx.peerLinks.linksOf(it).isNotEmpty() }
        }

        private suspend fun hasPoint(id: WakeKey): Boolean {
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
            val envelope = ctx.envelope(
                packetType = PacketType.SYSTEM,
                target = device,
                routingHeader = SystemPayload.PushWake(id.phone).encode(),
                expiresAt = now + attemptTimeout(id.kind),
                dispositionRequested = true,
            )
            return if (begin(id, envelope.packetId)) BuiltAttempt(envelope, OutboxTag.PushWake) else null
        }

        private fun attemptTimeout(kind: WakeKind): Duration = when (kind) {
            WakeKind.MESSAGE -> ctx.routerConfig.value.pushWakeMessageAttemptTimeout
            WakeKind.CALL -> ctx.routerConfig.value.pushWakeCallAttemptTimeout
        }

        override suspend fun canServeHere(id: WakeKey): Boolean =
            ownGateway.serves(id.phone) &&
                lock.withLock { wakes[id]?.withoutResult?.contains(ctx.localDeviceId) == false }

        override suspend fun serveHere(id: WakeKey) {
            val attempt = Uuid.random()
            if (!begin(id, attempt)) return
            lock.withLock { wakes[id]?.underWay = true }
            val until = ctx.clock.now() + attemptTimeout(id.kind)
            checkNotNull(scope) { "wakes are sent only while running" }.launch {
                val answer = guarded(
                    LogComponent.ROUTER,
                    LogEvent.PUSH_WAKE_FAILED,
                    "Push wake not sent by this device",
                    level = LogLevel.WARN,
                ) { ownGateway.forward(ctx.localDeviceId, id.phone, until) } ?: WakeAnswer.UNAVAILABLE
                core.onAttemptOutcome(outcomeOf(answer, attempt))
            }
        }

        private fun outcomeOf(answer: WakeAnswer, attempt: Uuid): OutboxOutcome {
            val reason = nackReasonOf(answer) ?: return OutboxOutcome.Acked(OutboxTag.PushWake, ctx.localDeviceId, attempt)
            return OutboxOutcome.Nacked(OutboxTag.PushWake, ctx.localDeviceId, attempt, reason)
        }

        /** False when the wake ended meanwhile. */
        private suspend fun begin(id: WakeKey, attempt: Uuid): Boolean = changing {
            val wake = wakes[id] ?: return@changing false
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
            changing { attempts.remove(outcome.packetId)?.also { wakes[it]?.tried = true } }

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
