package org.yapyap.routing.outbound

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.protocol.PacketType
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.BinaryEnvelope
import org.yapyap.protocol.envelopes.PacketNackReason
import org.yapyap.routing.link.LinkKeeper
import org.yapyap.routing.policy.OutboundPolicy
import org.yapyap.routing.policy.RelaySelectionPolicy
import org.yapyap.routing.presence.PeerAvailabilityRegistry
import org.yapyap.routing.router.OutboxOutcome
import org.yapyap.routing.router.RelayStatus
import org.yapyap.routing.router.RouterTransport
import org.yapyap.routing.router.RoutingContext
import org.yapyap.routing.store.OutboxEntry
import org.yapyap.routing.store.OutboxTag
import org.yapyap.routing.store.PacketOutbox
import org.yapyap.routing.store.RelayBackup
import org.yapyap.routing.store.RetryClass
import org.yapyap.transport.TransportException
import kotlin.concurrent.Volatile
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Instant
import kotlin.uuid.Uuid

internal class OutboxProcessor(
    private val ctx: RoutingContext,
    private val dispatcher: EnvelopeDispatcher,
    private val transportPolicy: OutboundPolicy,
    private val packetOutbox: PacketOutbox,
    maxIdlePoll: StateFlow<Duration>,
    /**
     * Peer-level presence: evidence a "not found" onion is stale, and the link/online events
     * that release a peer's waiting entries ([runIn] subscribes to them).
     */
    private val peerAvailabilityRegistry: PeerAvailabilityRegistry,
    /**
     * A due entry found no open link to its peer and was parked; whoever keeps links open
     * may want to try that peer now.
     */
    private val linkKeeper: LinkKeeper,
    /** Picks the relays a message's store-and-forward copies go to (see [backUpToRelays]). */
    private val relaySelection: RelaySelectionPolicy,
) {
    /**
     * Peers whose last Tor dispatch failed with [TransportException.TorException.OnionNotFound].
     * Tor remembers such misses for minutes, so once the peer is known to be online again
     * the cached miss must be dropped or its messages keep failing instantly.
     */
    private val notFoundPeers = MutableStateFlow<Set<PeerId>>(emptySet())

    private val outcomeFlow = MutableSharedFlow<OutboxOutcome>(extraBufferCapacity = 64)

    /**
     * How each tagged entry left the outbox (ACK, terminal NACK, expiry). Every row leaves
     * through [onDisposition] or the expiry prune in [processDue], so nothing ends unreported.
     * Untagged entries have nobody waiting and are not reported.
     */
    val outcomes: SharedFlow<OutboxOutcome> = outcomeFlow.asSharedFlow()

    /** Relay copies their target confirmed since the start. */
    private val deliveredRelayCopies = MutableStateFlow(0L)

    /**
     * Our messages whose relay copies no relay has confirmed yet: the message's packet id → its copies still
     * unanswered (packet id → relay). Only for [handOverToRelays], so copies queued before a restart are not in it.
     */
    private val unconfirmedBackups = MutableStateFlow<Map<Uuid, Map<Uuid, PeerId>>>(emptyMap())

    /**
     * Dispatches in progress (packet id → target). There is no processing round
     * to wait for: each due entry is claimed and sent on its own, so one slow
     * send (an offline peer can hold Tor for its whole budget) never delays
     * anything queued behind it. Guarded by [inFlightLock].
     */
    private val inFlight = HashMap<Uuid, PeerId>()
    private val inFlightLock = Mutex()

    /** Where sends run while [runIn] is active; null otherwise (sends then run inline, see [processDue]). */
    @Volatile
    private var dispatchScope: CoroutineScope? = null

    private val retryLoop = RetryLoop(
        earliestPendingRetryAt = { nextRetryWorthWaking() },
        clock = ctx.clock,
        processDue = { processDue() },
        maxIdlePoll = maxIdlePoll,
        onProcessFailed = { error ->
            AppLog.error(
                component = LogComponent.ROUTER,
                event = LogEvent.OUTBOX_PROCESS_FAILED,
                message = "Outbox processing failed",
                throwable = error,
            )
        },
    )

    fun runIn(scope: CoroutineScope): Job {
        // One group job owns the loop and the outbox's own input subscriptions, so stopping
        // the outbox stops all of them.
        val group = SupervisorJob(scope.coroutineContext[Job])
        val groupScope = CoroutineScope(scope.coroutineContext + group)
        val dispatchJob = SupervisorJob(group)
        dispatchScope = CoroutineScope(scope.coroutineContext + dispatchJob)
        // The outbox subscribes to its own inputs: a link coming up on either transport, or a
        // peer proving it is online, releases that peer's waiting entries.
        groupScope.launch { ctx.peerLinks.linkUps.collect { up -> onPeerOnline(up.peer) } }
        groupScope.launch { peerAvailabilityRegistry.onlineEvents.collect { onPeerOnline(it) } }
        retryLoop.runIn(groupScope)
        group.invokeOnCompletion {
            dispatchJob.cancel()
            dispatchScope = null
        }
        return group
    }

    fun wake() {
        retryLoop.notifyChanged()
    }

    /** Whether an entry carrying [tag] is still queued. */
    suspend fun hasQueued(tag: OutboxTag): Boolean = packetOutbox.hasTagged(tag)

    /** Whether [packetId]'s entry is still queued. */
    suspend fun isQueued(packetId: Uuid): Boolean = packetOutbox.isQueued(packetId)

    /** Whether [packetId] is a bootstrap packet in our outbox addressed to [target]. */
    suspend fun isPendingBootstrapTo(target: PeerId, packetId: Uuid): Boolean =
        packetOutbox.listAllForTarget(target).any {
            it.packetId == packetId && it.envelope.packetType == PacketType.BOOTSTRAP
        }

    /**
     * The target answered [packetId]: an ACK when [nackReason] is null, otherwise a NACK the
     * caller already judged terminal ([org.yapyap.routing.policy.nackActionFor]). Removes the
     * entry and reports its outcome.
     */
    suspend fun onDisposition(packetId: Uuid, nackReason: PacketNackReason? = null) {
        noteLeftOutbox(packetId, confirmed = nackReason == null)
        packetOutbox.remove(packetId)?.let { entry ->
            if (entry.isRelayCopy && nackReason == null) noteRelayDelivered(entry.envelope)
            report(entry) { tag, target ->
                if (nackReason == null) OutboxOutcome.Acked(tag, target, packetId) else OutboxOutcome.Nacked(
                    tag,
                    target,
                    packetId,
                    nackReason
                )
            }
        }
        wake()
    }

    /** Keeps [unconfirmedBackups]: one confirmed copy, or any end of the message itself, settles the message. */
    private fun noteLeftOutbox(packetId: Uuid, confirmed: Boolean) = unconfirmedBackups.update { backups ->
        val message = backups.entries.firstOrNull { packetId in it.value }?.key
        when {
            message == null -> backups - packetId
            confirmed || backups.getValue(message).size == 1 -> backups - message
            else -> backups + (message to backups.getValue(message) - packetId)
        }
    }

    private suspend fun report(entry: OutboxEntry, outcome: (OutboxTag, PeerId) -> OutboxOutcome) {
        val tag = entry.tag ?: return
        outcomeFlow.emit(outcome(tag, entry.envelope.target))
    }

    suspend fun enqueueAndWake(
        envelope: BinaryEnvelope,
        nextRetryAt: Instant,
        targetEndpoint: TorEndpoint? = null,
        relayBackup: RelayBackup = RelayBackup.NONE,
        tag: OutboxTag? = null,
        retryClass: RetryClass = RetryClass.STANDARD,
    ) {
        packetOutbox.enqueue(
            envelope,
            nextRetryAt,
            targetEndpoint = targetEndpoint,
            relayBackup = relayBackup,
            tag = tag,
            retryClass = retryClass,
        )
        wake()
    }

    /** Stores a relay copy held to [budgetBytes] ([PacketOutbox.enqueueRelayCopy]); false when it does not fit. */
    suspend fun enqueueRelayCopyAndWake(envelope: BinaryEnvelope, nextRetryAt: Instant, budgetBytes: Long): Boolean {
        if (!packetOutbox.enqueueRelayCopy(envelope, nextRetryAt, budgetBytes)) return false
        AppLog.info(
            component = LogComponent.ROUTER,
            event = LogEvent.RELAY_MESSAGE_HELD,
            message = "Holding a message for another device",
            fields = mapOf("target" to envelope.target, "packetId" to envelope.packetId),
        )
        wake()
        return true
    }

    private fun noteRelayDelivered(envelope: BinaryEnvelope) {
        deliveredRelayCopies.update { it + 1 }
        AppLog.info(
            component = LogComponent.ROUTER,
            event = LogEvent.RELAY_MESSAGE_DELIVERED,
            message = "Delivered a held message to its device",
            fields = mapOf("target" to envelope.target, "packetId" to envelope.packetId),
        )
    }

    suspend fun relayStatus(): RelayStatus = RelayStatus(
        heldMessages = packetOutbox.relayCopyCount(),
        heldBytes = packetOutbox.relayCacheBytes(),
        deliveredMessages = deliveredRelayCopies.value,
    )

    /**
     * Makes the relay copies of the direct message [envelope] if they are still owed
     * ([RelayBackup.PENDING]: at most once per message, also across restarts); returns how
     * many. A message is backed up only once the direct path looks doubtful: no link to its
     * peer, no ACK within `relayBackupAfter` of a send, a retry (the earlier attempt went
     * unacknowledged), or we are closing. While a link delivers, relays carry nothing. With no
     * relay to use the backup stays owed, for the next of these occasions.
     */
    suspend fun backUpToRelays(envelope: BinaryEnvelope, reason: String): Int {
        val copies = try {
            val made = relayCopies(envelope)
            if (made.isEmpty() || !packetOutbox.claimRelayBackup(envelope.packetId)) return 0
            unconfirmedBackups.update { it + (envelope.packetId to made.associate { copy -> copy.packetId to copy.target }) }
            made.onEach { copy -> packetOutbox.enqueue(copy, ctx.clock.now()) }.size
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.warn(
                component = LogComponent.ROUTER,
                event = LogEvent.OUTBOX_MESSAGE_QUEUED,
                message = "Relay backup failed",
                fields = mapOf("packetId" to envelope.packetId, "error" to e.toString()),
            )
            0
        }
        if (copies > 0) wake()
        AppLog.debug(
            component = LogComponent.ROUTER,
            event = LogEvent.OUTBOX_MESSAGE_QUEUED,
            message = "Backed up direct message to relays",
            fields = mapOf(
                "packetId" to envelope.packetId,
                "target" to envelope.target,
                "relays" to copies,
                "reason" to reason,
            ),
        )
        return copies
    }

    /**
     * For closing: gives the relays every message nobody has confirmed, however recent (a link may only look open),
     * and returns once each is confirmed by its recipient or by one relay. Copies whose relay has no open link are not
     * waited for; they go at the next start. A link that is dead without our knowing keeps this waiting, so the caller
     * bounds it.
     */
    suspend fun handOverToRelays() {
        packetOutbox.listPendingRelayBackups().forEach { backUpToRelays(it.envelope, reason = "closing") }
        unconfirmedBackups.first { backups ->
            backups.values.none { copies -> copies.values.any { ctx.peerLinks.linksOf(it).isNotEmpty() } }
        }
    }

    /**
     * One store-and-forward copy of the direct message [direct] per relay [relaySelection] picks
     * for its recipient: the same routing header and content in a new envelope, signed by us and
     * expiring with the original (a copy never outlives what it copies). Relays hold a copy and
     * forward it once the recipient surfaces, so delivery doesn't need the sender and the
     * recipient online at the same time.
     */
    private suspend fun relayCopies(direct: BinaryEnvelope): List<BinaryEnvelope> =
        relaySelection.selectRelays(direct.target).map { relay ->
            ctx.envelope(
                packetType = direct.packetType,
                target = relay,
                routingHeader = direct.routingHeader,
                content = direct.content,
                expiresAt = direct.expiresAt,
                dispositionRequested = true,
            )
        }

    /** [peerId] proved it is up (inbound traffic) or a link to it opened: its entries go now. */
    suspend fun onPeerOnline(peerId: PeerId) {
        val now = ctx.clock.now()
        // The peer just proved it's up; a miss Tor cached while it was down is now stale.
        if (peerId in notFoundPeers.value) refreshStaleLookup(peerId, reason = "peer came online")
        packetOutbox.setDueForTarget(peerId, now)
        wake()
        AppLog.info(
            component = LogComponent.ROUTER,
            event = LogEvent.OUTBOX_ONLINE_DUE_SET,
            message = "Peer online accelerated outbox retries",
            fields = mapOf(
                "peerId" to peerId,
                "nextRetryAt" to now,
            ),
        )
    }

    /**
     * Starts every due entry that isn't already in flight, within the in-flight
     * caps, and returns without waiting for the sends (while [runIn] is active).
     * Entries held back by a cap stay due; each finished send wakes the loop so
     * they go next. Each entry is claimed before its send — the attempt and next
     * retry time are recorded first — so an in-progress send stops counting as due.
     *
     * Not running ([runIn] inactive, e.g. tests driving it directly): the sends
     * run inline and this returns once they finish.
     */
    suspend fun processDue() {
        val now = ctx.clock.now()
        val config = ctx.routerConfig.value
        val pruned = packetOutbox.pruneExpired(now)
        pruned.forEach { entry ->
            noteLeftOutbox(entry.packetId, confirmed = false)
            report(entry) { tag, target ->
                OutboxOutcome.Expired(
                    tag,
                    target,
                    entry.envelope.packetId,
                )
            }
        }
        // Fair due query (design §6.2): targets already at their per-target in-flight cap
        // are hidden, so one capped peer never starves the rest. Due rows load without
        // envelope blobs: non-file rows first, then file rows, each oldest-first and bounded.
        val busyTargets = inFlightLock.withLock {
            inFlight.values.groupingBy { it }.eachCount()
                .filter { (_, count) -> count >= config.outboxMaxInFlightPerTarget }
                .keys.toList()
        }
        val dueIds = packetOutbox.listDueIds(
            now = now,
            nonFileLimit = config.outboxMaxInFlight * 2,
            fileLimit = config.outboxMaxInFlight * 4,
            excludeTargets = busyTargets,
        )
        val started = inFlightLock.withLock {
            buildList {
                for (due in dueIds) {
                    if (inFlight.size >= config.outboxMaxInFlight) break
                    if (due.packetId in inFlight) continue
                    if (inFlight.values.count { it == due.target } >= config.outboxMaxInFlightPerTarget) continue
                    inFlight[due.packetId] = due.target
                    add(due)
                }
            }
        }
        if (dueIds.isNotEmpty() || pruned.isNotEmpty()) {
            AppLog.debug(
                component = LogComponent.ROUTER,
                event = LogEvent.OUTBOX_PROCESSED,
                message = "Processing due outbox entries",
                fields = mapOf(
                    "dueCount" to dueIds.size,
                    "startedCount" to started.size,
                    "prunedCount" to pruned.size,
                ),
            )
        }
        if (started.isEmpty()) return
        // Envelopes load one row at a time, only for rows this pass claims.
        val hydrated = mutableMapOf<Uuid, OutboxEntry>()
        val claimed = started.mapNotNull { due ->
            val entry = packetOutbox.getByPacketId(due.packetId) ?: run {
                inFlightLock.withLock { inFlight.remove(due.packetId) }
                return@mapNotNull null
            }
            hydrated[due.packetId] = entry
            claim(entry, now)
        }
        val parked = started.mapNotNull { due ->
            if (claimed.none { it.entry.packetId == due.packetId }) hydrated[due.packetId] else null
        }
        if (parked.isNotEmpty()) park(parked, now)
        if (claimed.isEmpty()) return
        val scope = dispatchScope
        if (scope != null) {
            claimed.forEach { dispatch -> scope.launch { send(dispatch) } }
        } else {
            coroutineScope { claimed.map { dispatch -> async { send(dispatch) } }.awaitAll() }
        }
    }

    /**
     * When the retry loop's timer should next fire. Entries that are overdue but
     * can't start (in flight, or held by a cap) don't count: finishing sends wake
     * the loop for those. Counting them would make the timer fire at once, again
     * and again, for as long as a send outlasts its retry delay.
     */
    private suspend fun nextRetryWorthWaking(): Instant? {
        val now = ctx.clock.now()
        val earliest = packetOutbox.earliestPendingRetryAt() ?: return null
        if (earliest > now) return earliest
        val config = ctx.routerConfig.value
        val startable = inFlightLock.withLock {
            if (inFlight.size >= config.outboxMaxInFlight) return@withLock false
            val busyTargets = inFlight.values.groupingBy { it }.eachCount()
                .filter { (_, count) -> count >= config.outboxMaxInFlightPerTarget }
                .keys.toList()
            packetOutbox.listDueIds(
                now,
                nonFileLimit = config.outboxMaxInFlight * 2,
                fileLimit = config.outboxMaxInFlight * 4,
                excludeTargets = busyTargets,
            ).any { due ->
                due.packetId !in inFlight &&
                        inFlight.values.count { it == due.target } < config.outboxMaxInFlightPerTarget
            }
        }
        return if (startable) earliest else packetOutbox.earliestPendingRetryAfter(now)
    }

    private class ClaimedDispatch(
        val entry: OutboxEntry,
        val transport: RouterTransport,
        val now: Instant,
        val nextRetryAt: Instant,
    )

    /**
     * Records the attempt and picks the link, or returns null when no link to the peer is
     * open: sends never dial a peer themselves (keeping links open happens in the background,
     * see [org.yapyap.routing.link.LinkKeeper]), so the entry waits — see [park]. Entries with
     * an explicit endpoint (bootstrap to a newcomer, never a linked peer) are the exception
     * and have Tor dial a stream on demand.
     */
    private suspend fun claim(entry: OutboxEntry, now: Instant): ClaimedDispatch? {
        val envelope = entry.envelope
        val outbound = transportPolicy.resolve(
            target = envelope.target,
            links = ctx.peerLinks.linksOf(envelope.target),
            retries = entry.attempts,
        )
        val transport = outbound.transport
            ?: if (entry.targetEndpoint != null) RouterTransport.TOR else return null
        // A retry means the previous attempt went unacknowledged (also after a restart, when
        // the in-memory ACK timer of [send] is gone). Only rows still owing a backup (PENDING:
        // messages) make one; the claim gate in backUpToRelays enforces at-most-once.
        if (entry.attempts > 0 && entry.relayBackup == RelayBackup.PENDING) {
            backUpToRelays(entry.envelope, reason = "retry")
        }
        // Only file chunk rows retry at the flat delay (design §6.2): OFFERs and REQUESTs use the
        // message schedule. The row's own retry_class decides, never the tag kind.
        val nextRetryAt = if (entry.retryClass == RetryClass.FLAT) {
            now + ctx.routerConfig.value.fileChunkRetryDelay
        } else {
            now + outbound.retryDelay
        }
        packetOutbox.recordAttempt(envelope.packetId, nextRetryAt, now)
        return ClaimedDispatch(entry, transport, now, nextRetryAt)
    }

    /**
     * Entries whose peer has no open link: pushed back by `noLinkRecheckDelay` without
     * counting an attempt (a missing link says nothing about this packet), released from
     * the in-flight set, and their peers reported through [linkKeeper]. A link coming up
     * makes them due at once ([onPeerOnline]); the delay is only a safety net. Delivery
     * meanwhile rides on relay copies (made here if still owed) and the pull path.
     */
    private suspend fun park(entries: List<OutboxEntry>, now: Instant) {
        val until = now + ctx.routerConfig.value.noLinkRecheckDelay
        // An entry expiring sooner is looked at when it expires, so its expiry is reported then.
        entries.forEach { packetOutbox.deferRetry(it.packetId, minOf(until, it.envelope.expiresAt)) }
        // Only rows still owing a backup (PENDING: messages) make one; the claim gate enforces
        // at-most-once.
        entries.filter { it.relayBackup == RelayBackup.PENDING }
            .forEach { entry -> backUpToRelays(entry.envelope, reason = "no link") }
        inFlightLock.withLock { entries.forEach { inFlight.remove(it.packetId) } }
        val peers = entries.map { it.envelope.target }.distinct()
        AppLog.debug(
            component = LogComponent.ROUTER,
            event = LogEvent.OUTBOX_PROCESSED,
            message = "No open link; outbox entries wait for one",
            fields = mapOf("count" to entries.size, "peers" to peers.size, "recheckAt" to until),
        )
        peers.forEach { peer -> runCatching { linkKeeper.nudge(peer) } }
    }

    private suspend fun send(dispatch: ClaimedDispatch) {
        val envelope = dispatch.entry.envelope
        try {
            runCatching {
                dispatcher.dispatch(envelope, dispatch.transport, dispatch.entry.targetEndpoint)
            }.onSuccess {
                if (dispatch.transport == RouterTransport.TOR) notFoundPeers.update { it - envelope.target }
                if (dispatch.entry.relayBackup == RelayBackup.PENDING) awaitAckOrBackUp(dispatch.entry)
                AppLog.debug(
                    component = LogComponent.ROUTER,
                    event = LogEvent.OUTBOX_RETRY_DISPATCHED,
                    message = "Dispatched due outbox envelope",
                    fields = mapOf(
                        "packetId" to envelope.packetId,
                        "packetType" to envelope.packetType,
                        "target" to envelope.target,
                        "transport" to dispatch.transport,
                        "attempts" to dispatch.entry.attempts + 1,
                        "nextRetryAt" to dispatch.nextRetryAt,
                    ),
                )
            }.onFailure { error ->
                if (error is CancellationException) throw error
                // Retryable by design (offline peer, stale endpoint): the entry stays
                // queued with backoff and expiry prunes it. WARN, not ERROR — a stack
                // per attempt would bury real failures; the cause rides along as a field.
                AppLog.warn(
                    component = LogComponent.ROUTER,
                    event = LogEvent.OUTBOX_DISPATCH_FAILED,
                    message = "Failed to dispatch outbox envelope",
                    fields = mapOf(
                        "packetId" to envelope.packetId,
                        "target" to envelope.target,
                        "transport" to dispatch.transport,
                        "attempts" to dispatch.entry.attempts,
                        "nextRetryAt" to dispatch.nextRetryAt,
                        "error" to error.toString(),
                    ),
                )
                if (error is TransportException.TorException.OnionNotFound) {
                    notFoundPeers.update { it + envelope.target }
                    // Not found, yet the peer is online (it pinged us recently): Tor's miss is
                    // stale. Refresh and retry soon instead of after the normal backoff.
                    if (peerAvailabilityRegistry.isOnline(envelope.target) &&
                        refreshStaleLookup(envelope.target, reason = "online peer not found")
                    ) {
                        packetOutbox.setDueForTarget(
                            envelope.target,
                            dispatch.now + ctx.routerConfig.value.onionRefreshRetryDelay,
                        )
                    }
                }
            }
        } finally {
            withContext(NonCancellable) {
                inFlightLock.withLock { inFlight.remove(envelope.packetId) }
            }
            // A slot freed: entries held back by a cap (or made due meanwhile) go now.
            wake()
        }
    }

    /**
     * A link took the packet, but a link can look open after its peer vanished (Tor gives no
     * timely signal): unless the ACK removes the entry within `relayBackupAfter`, its relay
     * copies are made then. Called only for rows still owing a backup (PENDING), so chunks
     * and system packets start no timer; the claim gate enforces at-most-once.
     */
    private fun awaitAckOrBackUp(entry: OutboxEntry) {
        val scope = dispatchScope ?: return
        scope.launch {
            delay(ctx.routerConfig.value.relayBackupAfter)
            backUpToRelays(entry.envelope, reason = "no ACK in time")
        }
    }

    /** Asks the transport to drop Tor's cached lookups (throttled there); true when it did. */
    private suspend fun refreshStaleLookup(peerId: PeerId, reason: String): Boolean {
        val refreshed = runCatching { ctx.torTransport.refreshOnionLookups() }.getOrDefault(false)
        AppLog.info(
            component = LogComponent.ROUTER,
            event = LogEvent.OUTBOX_ONLINE_DUE_SET,
            message = if (refreshed) "Refreshed stale Tor lookup for peer" else "Stale Tor lookup for peer; refreshed recently, not again",
            fields = mapOf("peerId" to peerId, "reason" to reason),
        )
        return refreshed
    }
}
