package org.yapyap.routing.push

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.getAndUpdate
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
import org.yapyap.protocol.envelopes.PushTarget
import org.yapyap.protocol.envelopes.SystemPayload
import org.yapyap.routing.candidate.AttemptExecutor
import org.yapyap.routing.candidate.CallOutcome
import org.yapyap.routing.candidate.CandidateLedger
import org.yapyap.routing.candidate.CandidateRequestCore
import org.yapyap.routing.candidate.CandidateStrategy
import org.yapyap.routing.candidate.InMemoryCandidateLedger
import org.yapyap.routing.link.LinkKeeper
import org.yapyap.routing.outbound.OutboxProcessor
import org.yapyap.routing.policy.ReliableDevicePolicy
import org.yapyap.routing.presence.PeerAvailabilityRegistry
import org.yapyap.routing.router.Audience
import org.yapyap.routing.router.NodeActivity
import org.yapyap.routing.router.OutboxOutcome
import org.yapyap.routing.router.OutcomeConsumer
import org.yapyap.routing.router.Push
import org.yapyap.routing.router.PushGatewayStats
import org.yapyap.routing.router.RoutingContext
import org.yapyap.routing.store.OutboxTag
import org.yapyap.routing.store.PacketOutbox
import kotlin.time.Duration
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * [PushWakes] on the candidate loop that also asks for syncs and files: the id is a phone to wake, the candidates are
 * the providers that can reach it, and an attempt is a call that has one of them push and then waits for the phone.
 *
 * **When a message's wake is owed:** the outbox reports a row whose delivery looks doubtful
 * ([OutboxProcessor.doubtfulDeliveries]). With none of the account's desktops linked, the wake is owed at once;
 * otherwise only if no desktop confirms the message within `RouterConfig.pushDesktopAckWait`, or before this device
 * closes ([handOverToProviders]). The row's mark holds that, so a restart goes on where it was.
 * What no row holds, a message whose session is not ready or one this device received, is owed in memory.
 *
 * **Until when:** the phone is heard from, the message is delivered, confirmed by a desktop or expired, or the
 * ringing ends. For a target whose push doesn't wake the phone ([PushTarget.wakesDevice]) also once one is
 * accepted: the phone shows up when its user opens the app, and another push would alert them again for the same thing.
 *
 * **Which provider:** a linked one, the most reliable first. One that accepted a push without the phone showing up
 * comes after the others for every phone, in memory, until a phone it woke shows up. Once the phone was sent
 * `RouterConfig.pushWakeMinPushes`, by one provider again if there is no other, each that sent one is not asked again
 * for that wake until another message comes. This device pushes itself when it can.
 */
internal class DefaultPushWakes(
    private val ctx: RoutingContext,
    private val outbox: OutboxProcessor,
    private val rows: PacketOutbox,
    private val ownGateway: PushGatewayService,
    private val availability: PeerAvailabilityRegistry,
    linkKeeper: LinkKeeper,
    maxIdlePoll: StateFlow<Duration>,
) : PushWakes, Push, OutcomeConsumer {

    private sealed interface Event {
        data object Started : Event
        class Undelivered(val message: UndeliveredMessage) : Event
        class DesktopSilent(val message: UndeliveredMessage) : Event
        data object Closing : Event
        class HandedOver(val messages: Collection<MessageId>) : Event
        class Confirmed(val device: PeerId, val messageId: MessageId) : Event
        class Ringing(val devices: Collection<PeerId>, val until: Instant) : Event
        class RingingEnded(val devices: Collection<PeerId>) : Event
        class LinkUp(val device: PeerId) : Event
    }

    /** [messageId] may not reach [phone] by itself. [row] is its outbox packet, null when it has none. */
    private data class UndeliveredMessage(val phone: PeerId, val messageId: MessageId, val row: Uuid?)

    /** A wake under way. [until] ends a call's; a message's ends with what [hasPoint] looks at. */
    private class Wake(var filedAt: Instant, var until: Instant) {
        /** Providers that accepted a push the phone didn't follow. */
        val withoutResult = mutableSetOf<PeerId>()

        /** The pushes [withoutResult] stands for: a provider may have sent more than one. */
        var pushesWithoutResult = 0
    }

    private val events = Channel<Event>(Channel.UNLIMITED)

    /** How many of [events] were not handled yet. */
    private val unhandled = MutableStateFlow(0)

    /** The requests to other providers without an outcome yet, by packet. */
    private val requests = MutableStateFlow<Map<Uuid, CompletableDeferred<OutboxOutcome>>>(emptyMap())

    /** Guards [wakes], with the marks of their rows, [owedInMemory] and [confirmed]. Never held while calling [core]. */
    private val lock = Mutex()
    private val wakes = HashMap<WakeKey, Wake>()

    /** Messages a phone is owed a wake for that no outbox row holds that of, until they expire. */
    private val owedInMemory = HashMap<PeerId, HashMap<MessageId, Instant>>()

    /** Wakes whose push was accepted, while the phone has time to show up, and the provider that sent it. */
    private val arriving = MutableStateFlow<Map<WakeKey, PeerId>>(emptyMap())

    /** Messages that the desktops of the phone's account still have time to confirm. */
    private val awaitingDesktop = MutableStateFlow<Set<UndeliveredMessage>>(emptySet())

    private val _unwakeableAccounts = MutableStateFlow<Set<AccountId>>(emptySet())

    override val unwakeableAccounts: StateFlow<Set<AccountId>> = _unwakeableAccounts.asStateFlow()

    override val gatewayStats: StateFlow<PushGatewayStats> get() = ownGateway.stats

    /** The phones nobody can wake, since when, listed or not yet; only the job that finds them uses it. */
    private var unwakeableSince: Map<PeerId, Instant> = emptyMap()

    /** Something [unwakeableAccounts] depends on changed. */
    private val unwakeableStale = Channel<Unit>(Channel.CONFLATED)

    /**
     * Messages a desktop of the account confirmed lately, until when that counts: its confirmation may come before
     * the phone is owed a wake that could be cleared.
     */
    private val confirmed = HashMap<Pair<AccountId, MessageId>, Instant>()

    /** Providers whose last accepted push had no result. */
    private val doubted = MutableStateFlow<Set<PeerId>>(emptySet())

    private val strategy = WakeStrategy()
    private val providerPolicy = ReliableDevicePolicy(ctx, availability) { doubted.value }
    private val core = CandidateRequestCore(
        ctx = ctx,
        strategy = strategy,
        peerPolicy = providerPolicy,
        // An attempt mostly waits: what sends the pushes, the outbox and the own gateway, has its own limit.
        executor = AttemptExecutor.Call(flowOf(Int.MAX_VALUE), ::attempt),
        maxIdlePoll = maxIdlePoll,
        linkKeeper = linkKeeper,
    )

    /** Whether a wake waits for its first try or is being tried ([NodeActivity.delivering]). */
    val busy: Flow<Boolean> = combine(core.activity, awaitingDesktop) { wakes, messages ->
        wakes.isNotEmpty() || messages.isNotEmpty()
    }.distinctUntilChanged()

    override val outcomeTags: Set<OutboxTag.Kind> = setOf(OutboxTag.Kind.PUSH_WAKE)

    override fun offerOutcome(outcome: OutboxOutcome) {
        requests.value[outcome.packetId]?.complete(outcome)
    }

    override fun callRinging(devices: Collection<PeerId>, duration: Duration) =
        post(Event.Ringing(devices, ctx.clock.now() + duration))

    override fun callEnded(devices: Collection<PeerId>) = post(Event.RingingEnded(devices))

    override fun messageDeferred(device: PeerId, messageId: MessageId) =
        post(Event.Undelivered(UndeliveredMessage(device, messageId, row = null)))

    override fun messageConfirmed(device: PeerId, messageId: MessageId) = post(Event.Confirmed(device, messageId))

    override fun wakePhones(messages: Collection<MessageId>) = post(Event.HandedOver(messages))

    /**
     * For closing, after [OutboxProcessor.handOverToRelays]: a message no desktop has confirmed by now is owed its wake
     * at once, since nobody is left to wait for the desktop (its link may only look open). Returns once every wake
     * filed so far was asked of a provider and answered, or has none to ask right now; the caller bounds it.
     */
    suspend fun handOverToProviders() {
        post(Event.Closing)
        // The flows only say when to look: a handled event may be seen here before the wake it left. That is set first,
        // so reading the values in this order never misses it.
        combine(unhandled, core.activity, arriving) { _, _, _ -> }
            .first { unhandled.value == 0 && core.activity.value.keys.all { it in arriving.value } }
    }

    private fun post(event: Event) {
        unhandled.update { it + 1 }
        events.trySend(event)
    }

    override fun runIn(scope: CoroutineScope): List<Job> {
        post(Event.Started)
        return listOf(
            core.runIn(scope),
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                ctx.peerLinks.linkUps.collect { post(Event.LinkUp(it.peer)) }
            },
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                merge(ctx.peerLinks.linkUps, ctx.peerLinks.linkDowns, core.activity, arriving)
                    .collect { unwakeableStale.trySend(Unit) }
            },
            scope.launch {
                while (true) {
                    if (messagesWait()) {
                        // Nothing signals an expired message, or a change of the providers or of the phone's target.
                        withTimeoutOrNull(untilUnwakeableRecheck()) { unwakeableStale.receive() }
                    } else {
                        unwakeableStale.receive()
                    }
                    guarded(LogComponent.ROUTER, LogEvent.PUSH_WAKE_FAILED, "Accounts nobody can wake not found", level = LogLevel.WARN) {
                        val now = ctx.clock.now()
                        unwakeableSince = findUnwakeablePhones().associateWith { unwakeableSince[it] ?: now }
                        val listed = unwakeableSince.filterValues { now - it >= ctx.routerConfig.value.unwakeableAfter }
                        _unwakeableAccounts.value = accountsOf(listed.keys)
                    }
                }
            },
            scope.launch {
                outbox.doubtfulDeliveries.collect {
                    post(Event.Undelivered(UndeliveredMessage(it.target, it.messageId, row = it.packetId)))
                }
            },
            scope.launch {
                val waits = this
                for (event in events) {
                    guarded(LogComponent.ROUTER, LogEvent.PUSH_WAKE_FAILED, "Push wake not handled", level = LogLevel.WARN) {
                        handle(event, waits)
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
            is Event.Undelivered -> onUndelivered(event.message, scope)
            is Event.DesktopSilent -> onDesktopSilent(event.message)
            Event.Closing -> awaitingDesktop.value.forEach { onDesktopSilent(it) }
            is Event.HandedOver -> onHandedOver(event.messages)
            is Event.Confirmed -> onConfirmed(event.device, event.messageId)
            is Event.Ringing -> {
                val phones = event.devices.filter { ctx.devices.getPushTarget(it) != null }
                if (phones.isEmpty()) logNoWake("none of the ringing devices takes pushes", WakeKind.CALL)
                phones.forEach { file(WakeKey(it, WakeKind.CALL), event.until) }
            }

            is Event.RingingEnded -> event.devices.forEach { end(WakeKey(it, WakeKind.CALL)) }
            is Event.LinkUp -> onPhoneArrived(event.device)
        }
    }

    /** Owes the wake at once, or once the account's linked desktops had time to confirm the message. */
    private suspend fun onUndelivered(message: UndeliveredMessage, scope: CoroutineScope) {
        if (ctx.devices.getPushTarget(message.phone) == null) return
        if (isAwake(message.phone)) return logNoWake("the phone is awake", WakeKind.MESSAGE, message.phone)
        if (linkedDesktopsOf(message.phone).isEmpty()) return owe(message)
        if (message in awaitingDesktop.getAndUpdate { it + message }) return
        scope.launch {
            delay(ctx.routerConfig.value.pushDesktopAckWait)
            post(Event.DesktopSilent(message))
        }
    }

    private suspend fun onDesktopSilent(message: UndeliveredMessage) {
        // The phone's link came up meanwhile.
        if (message !in awaitingDesktop.value) return
        try {
            if (!isAwake(message.phone)) owe(message)
        } finally {
            awaitingDesktop.update { it - message }
        }
    }

    /** Owes the wake unless a desktop confirmed the message meanwhile, or its row is gone. */
    private suspend fun owe(message: UndeliveredMessage) {
        if (isConfirmed(message.phone, message.messageId)) {
            return logNoWake("a desktop of the account has the message", WakeKind.MESSAGE, message.phone)
        }
        file(WakeKey(message.phone, WakeKind.MESSAGE), Instant.DISTANT_FUTURE) {
            if (message.row != null) return@file rows.markWakeOwed(message.row)
            oweInMemory(message.phone, listOf(message.messageId))
            true
        }
    }

    /** Under [lock]. */
    private fun oweInMemory(phone: PeerId, messages: Collection<MessageId>) {
        val expiresAt = ctx.clock.now() + ctx.routerConfig.value.binaryEnvelopeLifetime
        messages.associateWithTo(owedInMemory.getOrPut(phone) { HashMap() }) { expiresAt }
    }

    private suspend fun onHandedOver(messages: Collection<MessageId>) {
        val phones = devicesOfSameAccount(ctx.localDeviceId).filter { ctx.devices.getPushTarget(it) != null }
        if (phones.isEmpty()) logNoWake("none of the user's other devices takes pushes", WakeKind.MESSAGE)
        for (phone in phones) {
            if (isAwake(phone)) {
                logNoWake("the phone is awake", WakeKind.MESSAGE, phone)
                continue
            }
            file(WakeKey(phone, WakeKind.MESSAGE), Instant.DISTANT_FUTURE) {
                oweInMemory(phone, messages)
                true
            }
        }
    }

    private suspend fun messagesWait(): Boolean = lock.withLock { wakes.keys.any { it.kind == WakeKind.MESSAGE } }

    /** Until the next phone nobody can wake is listed, and at most `RouterConfig.unwakeableRecheck`. */
    private fun untilUnwakeableRecheck(): Duration {
        val config = ctx.routerConfig.value
        val now = ctx.clock.now()
        val untilListed = unwakeableSince.values.map { it + config.unwakeableAfter - now }.filter { it > Duration.ZERO }
        return (untilListed + config.unwakeableRecheck).min()
    }

    /** The phones a message waits for that nobody can wake now. */
    private suspend fun findUnwakeablePhones(): Set<PeerId> {
        val waiting = lock.withLock { wakes.keys.filter { it.kind == WakeKind.MESSAGE } }
        return waiting.filter { nobodyToAsk(it, before = it.phone in unwakeableSince) }.map { it.phone }.toSet()
    }

    /** The accounts of the [unwakeable] phones, without those that have another phone that takes pushes. */
    private suspend fun accountsOf(unwakeable: Set<PeerId>): Set<AccountId> =
        unwakeable.mapNotNull { ctx.devices.getAccountIdForDevice(it) }.toSet().filterTo(mutableSetOf()) { account ->
            ctx.devices.getAllPeerDevicesForAccount(account, Audience.USERS)
                .all { it in unwakeable || ctx.devices.getPushTarget(it) == null }
        }

    /**
     * [phone]'s link is open and it was heard from lately: it is awake, whatever keeps an ACK or a session. Not after its
     * goodbye, which a link may outlast.
     */
    private fun isAwake(phone: PeerId): Boolean {
        val heardSince = ctx.clock.now() - ctx.routerConfig.value.relayBackupAfter
        return availability.isOnline(phone) && ctx.peerLinks.linksOf(phone).isNotEmpty() &&
                (availability.lastSeen(phone) ?: Instant.DISTANT_PAST) > heardSince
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
            others.forEach { owedInMemory[it]?.remove(messageId) }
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

    /**
     * Starts waking [key]'s phone, or goes on with a wake under way: what is new may ask every provider again. [owe]
     * notes what the wake is for, under [lock]; false when that is gone, and then nothing is filed.
     */
    private suspend fun file(key: WakeKey, until: Instant, owe: suspend () -> Boolean = { true }) {
        lock.withLock {
            if (!owe()) return
            val wake = wakes.getOrPut(key) { Wake(ctx.clock.now(), until) }
            wake.filedAt = ctx.clock.now()
            wake.until = maxOf(wake.until, until)
            wake.withoutResult.clear()
            wake.pushesWithoutResult = 0
        }
        logWanted(key)
        core.askAnew(key)
    }

    private fun logNoWake(reason: String, kind: WakeKind, phone: PeerId? = null) = AppLog.info(
        component = LogComponent.ROUTER,
        event = LogEvent.PUSH_WAKE_DROPPED,
        message = "No push: $reason",
        fields = listOfNotNull("kind" to kind, phone?.let { "phone" to it }).toMap(),
    )

    /** Says who could push: a wake nobody can be asked for leaves no other line. */
    private suspend fun logWanted(key: WakeKey) {
        val providers = strategy.candidateDevices(key)
        val reachable = providers.count { it == ctx.localDeviceId || ctx.peerLinks.linksOf(it).isNotEmpty() }
        AppLog.info(
            component = LogComponent.ROUTER,
            event = LogEvent.PUSH_WAKE_WANTED,
            message = "A phone is to be woken",
            fields = mapOf(
                "phone" to key.phone, "kind" to key.kind, "providers" to providers.size, "reachable" to reachable,
            ),
        )
    }

    /** Ends [key]'s wake, if there is one. */
    private suspend fun end(key: WakeKey) {
        lock.withLock { drop(key) }
        core.cancel(key)
    }

    /** Drops what is kept for [key]'s wake; under [lock]. */
    private suspend fun drop(key: WakeKey) {
        if (wakes.remove(key) == null || key.kind != WakeKind.MESSAGE) return
        owedInMemory.remove(key.phone)
        // A row still waiting for its ACK may come to owe a wake again.
        rows.resetOwedWakes(key.phone)
    }

    /** [device]'s link came up. When it is a phone being woken, the provider that got it there works. */
    private suspend fun onPhoneArrived(device: PeerId) {
        awaitingDesktop.update { messages -> messages.filterNot { it.phone == device }.toSet() }
        lock.withLock { owedInMemory.remove(device) }
        for (kind in WakeKind.entries) {
            val key = WakeKey(device, kind)
            val withoutResult = lock.withLock { wakes[key]?.withoutResult?.toSet() } ?: continue
            // The push service holds a push for a phone that was off, so an earlier provider may have done it.
            val woke = arriving.value[key]?.let(::setOf) ?: withoutResult
            doubted.update { it - woke }
            end(key)
        }
    }

    /**
     * Has [provider] push, and gives the phone time to show up; again while the phone is due another push and no other
     * provider can send it. A phone that shows up ends the wake, and this with it.
     */
    private suspend fun attempt(key: WakeKey, provider: PeerId): CallOutcome {
        while (true) {
            when (pushAndWait(key, provider)) {
                WakeAnswer.DECLINED -> return CallOutcome.Declined
                WakeAnswer.UNAVAILABLE -> return CallOutcome.Unanswered
                WakeAnswer.ACCEPTED -> if (!hasPoint(key) || !isDueAnotherPushFrom(provider, key)) return CallOutcome.Unanswered
            }
        }
    }

    /** Whether [key]'s phone was sent fewer pushes than it is due, and only [provider] can send the next. */
    private suspend fun isDueAnotherPushFrom(provider: PeerId, key: WakeKey): Boolean {
        val candidates = strategy.candidateDevices(key)
        if (provider !in candidates) return false
        val tried = lock.withLock { wakes[key]?.withoutResult?.toSet().orEmpty() }
        return providerPolicy.pickNextDevice(candidates, strategy.ledger.declinedDevices(key) + tried) == null
    }

    /** One push by [provider], and the wait for the phone once it was accepted. */
    private suspend fun pushAndWait(key: WakeKey, provider: PeerId): WakeAnswer {
        // It may have ended since the provider was picked.
        if (!hasPoint(key)) return WakeAnswer.UNAVAILABLE
        val config = ctx.routerConfig.value
        val (timeout, arrivalWait) = when (key.kind) {
            WakeKind.MESSAGE -> config.pushWakeMessageAttemptTimeout to config.pushWakeMessageArrivalWait
            WakeKind.CALL -> config.pushWakeCallAttemptTimeout to config.pushWakeCallArrivalWait
        }
        val until = ctx.clock.now() + timeout
        val answer = if (provider == ctx.localDeviceId) {
            ownGateway.forward(provider, key.phone, until)
        } else {
            request(provider, key.phone, until)
        }
        AppLog.info(
            component = LogComponent.ROUTER,
            event = if (answer == WakeAnswer.ACCEPTED) LogEvent.PUSH_WAKE_SENT else LogEvent.PUSH_WAKE_FAILED,
            message = "A provider was asked to push",
            fields = mapOf("phone" to key.phone, "kind" to key.kind, "provider" to provider, "answer" to answer),
        )
        if (answer != WakeAnswer.ACCEPTED) return answer
        if (ctx.devices.getPushTarget(key.phone)?.wakesDevice == false) {
            onAlerted(key)
            return answer
        }
        arriving.update { it + (key to provider) }
        try {
            delay(arrivalWait)
            // A wake with no point any more, a phone heard from included, says nothing about the provider.
            if (hasPoint(key)) {
                lock.withLock {
                    wakes[key]?.let {
                        it.withoutResult += provider
                        it.pushesWithoutResult++
                    }
                }
                doubted.update { it + provider }
            }
        } finally {
            arriving.update { it - key }
        }
        return answer
    }

    /** The phone's user was told of what [key]'s wake was for, which ends it; only something new tells them again. */
    private suspend fun onAlerted(key: WakeKey) = lock.withLock {
        // Before [drop], which would have the rows want a wake again.
        if (key.kind == WakeKind.MESSAGE) rows.clearOwedWakes(key.phone)
        drop(key)
    }

    /** Asks [provider] to push to [phone]; no answer by [until] counts as [WakeAnswer.UNAVAILABLE]. */
    private suspend fun request(provider: PeerId, phone: PeerId, until: Instant): WakeAnswer {
        val envelope = ctx.envelope(
            packetType = PacketType.SYSTEM,
            target = provider,
            routingHeader = SystemPayload.PushWake(phone).encode(),
            expiresAt = until,
            dispositionRequested = true,
        )
        val outcome = CompletableDeferred<OutboxOutcome>()
        requests.update { it + (envelope.packetId to outcome) }
        try {
            outbox.enqueueAndWake(envelope, nextRetryAt = ctx.clock.now(), tag = OutboxTag.PushWake)
            return when (val result = outcome.await()) {
                is OutboxOutcome.Acked -> WakeAnswer.ACCEPTED
                is OutboxOutcome.Nacked ->
                    if (CandidateRequestCore.isDecline(result.reason)) WakeAnswer.DECLINED else WakeAnswer.UNAVAILABLE

                is OutboxOutcome.Expired -> WakeAnswer.UNAVAILABLE
            }
        } finally {
            requests.update { it - envelope.packetId }
        }
    }

    /**
     * Whether [key]'s wake still has a point and was tried, but no provider that can reach the phone is linked or all
     * that are have declined. One that took a push without the phone showing up counts as able to: the phone may be off.
     * While a provider is still to answer, the answer is the one of [before], so that a further message to the same
     * phone changes nothing by itself.
     */
    private suspend fun nobodyToAsk(key: WakeKey, before: Boolean): Boolean {
        val pushTaken = key in arriving.value || lock.withLock { wakes[key]?.withoutResult?.isNotEmpty() == true }
        if (pushTaken || !hasPoint(key)) return false
        if (key in core.activity.value) return before
        return providerPolicy.pickNextDevice(strategy.candidateDevices(key), strategy.ledger.declinedDevices(key)) == null
    }

    private suspend fun hasPoint(key: WakeKey): Boolean = lock.withLock { hasPointLocked(key) }

    private suspend fun hasPointLocked(key: WakeKey): Boolean {
        val wake = wakes[key] ?: return false
        val now = ctx.clock.now()
        if ((availability.lastSeen(key.phone) ?: Instant.DISTANT_PAST) > wake.filedAt) return false
        return when (key.kind) {
            WakeKind.MESSAGE ->
                owedInMemory[key.phone]?.values.orEmpty().any { it > now } || rows.hasOwedWake(key.phone, now)

            WakeKind.CALL -> now < wake.until
        }
    }

    private inner class WakeStrategy : CandidateStrategy<WakeKey> {
        override val ledger: CandidateLedger<WakeKey> = InMemoryCandidateLedger()

        /** The providers that can reach the phone, this device among them, without those that had their turn ([attempt]). */
        override suspend fun candidateDevices(id: WakeKey): List<PeerId> {
            val target = ctx.devices.getPushTarget(id.phone) ?: return emptyList()
            val hadTheirTurn = lock.withLock {
                wakes[id]?.takeIf { it.pushesWithoutResult >= ctx.routerConfig.value.pushWakeMinPushes }
                    ?.withoutResult?.toSet().orEmpty()
            }
            val others = ctx.devices.getPushProviders(target).filter { it != id.phone && it != ctx.localDeviceId }
            val providers = if (ownGateway.serves(id.phone)) others + ctx.localDeviceId else others
            return providers.filter { it !in hadTheirTurn }
        }

        override suspend fun idsWithCandidate(device: PeerId): List<WakeKey> =
            lock.withLock { wakes.keys.toList() }.filter { device in candidateDevices(it) }

        override fun retryDelay(id: WakeKey, attempts: Int): Duration = when (id.kind) {
            WakeKind.MESSAGE -> ctx.routerConfig.value.candidateRetryDelayAfter(attempts)
            WakeKind.CALL -> ctx.routerConfig.value.pushWakeCallRetryDelay
        }

        /** A wake without a point is dropped here, before one filed after it can take its place. */
        override suspend fun isWanted(id: WakeKey): Boolean =
            lock.withLock { hasPointLocked(id).also { if (!it) drop(id) } }
    }
}
