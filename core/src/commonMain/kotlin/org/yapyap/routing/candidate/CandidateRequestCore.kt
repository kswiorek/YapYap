package org.yapyap.routing.candidate

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.PacketNackReason
import org.yapyap.routing.link.LinkKeeper
import org.yapyap.routing.outbound.RetryLoop
import org.yapyap.routing.policy.SyncPeerPolicy
import org.yapyap.routing.router.OutboxOutcome
import org.yapyap.routing.router.RoutingContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Instant

/**
 * Shared candidate-asking loop (design §9): one candidate device per attempt, link-filtered
 * like every other send. Only devices with an open link are asked; with none, the candidates'
 * links are nudged and the id waits until one comes up.
 *
 * Outbox attempts go through the outbox with a short lifetime, call attempts run bounded
 * beside the due loop, and each outcome comes back through `onAttemptOutcome` (outbox) or
 * the call's own [CallOutcome]:
 * - a decline (`DECLINED`, or `UNSUPPORTED_TYPE` from a build that can't serve) rules that
 *   device out for this id;
 * - expiry or any other NACK leaves the device askable but behind the other candidates;
 * either way the next candidate is asked at once if there is one. An ACK leaves the
 * backoff to schedule the next attempt, and hands off to [OutboxAttemptStrategy.onSuccess].
 */
internal class CandidateRequestCore<K>(
    private val ctx: RoutingContext,
    private val strategy: CandidateStrategy<K>,
    private val peerPolicy: SyncPeerPolicy,
    private val executor: AttemptExecutor<K>,
    maxIdlePoll: StateFlow<Duration>,
    /** No candidate has an open link: whoever keeps links open may want to try these now. */
    private val linkKeeper: LinkKeeper,
) {
    /**
     * Devices whose attempt went unanswered (expired, or a NACK that isn't a
     * decline), asked again only after the other candidates. In memory: a restart forgets it,
     * which costs at most one more attempt each.
     */
    private val unanswered = HashMap<K, MutableSet<PeerId>>()
    private val unansweredLock = Mutex()

    /** Rows with a running (or slot-waiting) Call: postponed by the due loop until the call ends. */
    private val running = MutableStateFlow<Map<K, Job>>(emptyMap())

    /** Held while an id is filed or dropped, so that one wanted anew is never dropped for having been unwanted before. */
    private val filing = Mutex()

    private val _activity = MutableStateFlow<Map<K, AskingState>>(emptyMap())

    /**
     * What is going on right now, of the ids filed since the start: those about to be asked for, and those with an
     * attempt out. An id that rests until its next retry or a candidate's link is not in it.
     */
    val activity: StateFlow<Map<K, AskingState>> = _activity.asStateFlow()

    /** Calls holding a slot right now, bounded by [AttemptExecutor.Call.maxConcurrent]. */
    private val activeCalls = MutableStateFlow(0)

    private val retryLoop = RetryLoop(
        earliestPendingRetryAt = { strategy.ledger.earliestDueAt() },
        clock = ctx.clock,
        // Call attempts launch as children of the due loop's own job, so stopping the loop
        // stops them; the due pass itself never waits for them.
        processDue = { processDue(CoroutineScope(currentCoroutineContext())) },
        maxIdlePoll = maxIdlePoll,
        onProcessFailed = { error ->
            AppLog.error(
                component = LogComponent.ROUTER,
                event = LogEvent.SYNC_PROCESS_FAILED,
                message = "Failed to process candidate requests",
                throwable = error,
            )
        },
    )

    fun runIn(scope: CoroutineScope): Job {
        scope.launch {
            ctx.peerLinks.linkUps.collect { up -> onLinkUp(up.peer) }
        }
        return retryLoop.runIn(scope)
    }

    fun wake() {
        retryLoop.notifyChanged()
    }

    /** Starts asking for [id] (idempotent). */
    suspend fun start(id: K, firstAttemptAt: Instant) {
        filing.withLock { track(id, firstAttemptAt) }
        wake()
    }

    private suspend fun track(id: K, firstAttemptAt: Instant) {
        // Before its row is there: from then on the loop may make its first attempt.
        val marked = _activity.getAndUpdate { if (id in it) it else it + (id to AskingState.DUE) }.let { id !in it }
        var new = false
        try {
            new = strategy.ledger.start(id, firstAttemptAt)
        } finally {
            if (marked && !new) _activity.update { if (it[id] == AskingState.DUE) it - id else it }
        }
    }

    /**
     * [devices] can serve [id] after all. When every candidate device has declined (the id
     * is inert), they may be asked again; mid-round rotation is left alone, so one candidate
     * cannot hog the requests while others never get a turn.
     */
    suspend fun reopen(id: K, devices: Collection<PeerId>) {
        val declined = strategy.ledger.declinedDevices(id)
        if (declined.isEmpty()) return
        val candidates = candidateDevices(id)
        if (candidates.any { it !in declined }) return
        strategy.ledger.removeDeclined(id, devices)
        strategy.ledger.advanceToNow(listOf(id), ctx.clock.now())
        wake()
    }

    /**
     * [id] is wanted, perhaps anew: its silent candidates count as untried, and one is asked now, or once the attempt
     * under way has ended.
     */
    suspend fun askAnew(id: K) {
        val now = ctx.clock.now()
        filing.withLock {
            unansweredLock.withLock { unanswered.remove(id) }
            _activity.update { if (id in it) it else it + (id to AskingState.DUE) }
            strategy.ledger.start(id, now)
            strategy.ledger.advanceToNow(listOf(id), now)
        }
        wake()
    }

    /** Asks for those of [ids] now that are about to be asked for ([AskingState.DUE]), whatever their first attempt's time. */
    suspend fun hurry(ids: Collection<K>) {
        val due = ids.filter { _activity.value[it] == AskingState.DUE }
        if (due.isEmpty()) return
        strategy.ledger.advanceToNow(due, ctx.clock.now())
        wake()
    }

    /** How one attempt's outbox entry ended (Outbox executor only; Call maps its own outcomes). */
    suspend fun onAttemptOutcome(outcome: OutboxOutcome) {
        val outboxStrategy = (executor as? AttemptExecutor.Outbox<K>)?.strategy ?: return
        val id = outboxStrategy.resolveOutcome(outcome) ?: return
        when (outcome) {
            is OutboxOutcome.Acked -> when (val action = outboxStrategy.onSuccess(id, outcome.target)) {
                is SuccessAction.Done -> forget(id)
                is SuccessAction.AwaitUntil -> {
                    strategy.ledger.setWaiting(id, outcome.target, action.until)
                    rest(id)
                }
            }

            is OutboxOutcome.Nacked -> if (isDecline(outcome.reason)) {
                onDeclined(id, outcome.target)
            } else {
                onUnanswered(id, outcome.target)
            }

            is OutboxOutcome.Expired -> onUnanswered(id, outcome.target)
        }
    }

    /** [deviceId] won't serve [id]: never ask it again for this id; ask the next one now. */
    suspend fun onDeclined(id: K, deviceId: PeerId) {
        strategy.ledger.addDeclined(id, deviceId)
        strategy.ledger.clearWaiting(id)
        askNext(id)
    }

    /** Has the next candidate of [id] asked now. */
    private suspend fun askNext(id: K) {
        // One dropped meanwhile stays dropped.
        _activity.update { if (id in it) it + (id to AskingState.DUE) else it }
        strategy.ledger.advanceToNow(listOf(id), ctx.clock.now())
        wake()
    }

    /** Nothing goes on for [id] until its next retry. */
    private fun rest(id: K) = _activity.update { it - id }

    /**
     * [deviceId]'s attempt went unanswered without ruling it out: deprioritize it behind
     * the other candidates (a WAITING timeout lands here too).
     */
    private suspend fun noteSilent(id: K, deviceId: PeerId) {
        unansweredLock.withLock {
            unanswered.getOrPut(id) { mutableSetOf() }.add(deviceId)
        }
    }

    /**
     * Asks the next candidate now if one that can be asked hasn't declined or gone unanswered;
     * otherwise the backoff decides, so the only linked device isn't asked again as fast as it
     * fails. A candidate without a link is asked when its link comes up ([onLinkUp]).
     */
    private suspend fun onUnanswered(id: K, deviceId: PeerId) {
        noteSilent(id, deviceId)
        val silent = unansweredLock.withLock { unanswered[id]?.toSet().orEmpty() }
        val declined = strategy.ledger.declinedDevices(id)
        if (peerPolicy.pickNextDevice(candidateDevices(id), declined + silent) != null) askNext(id) else rest(id)
    }

    /**
     * Drops the core's state for [id] from outside the due loop (e.g. an OFFER arrived). A running call goes on: it
     * may be what brings the answer.
     */
    suspend fun forgetExternal(id: K) = filing.withLock { forget(id) }

    /** Stops asking for [id], a running call included. */
    suspend fun cancel(id: K) {
        running.value[id]?.let { call ->
            call.cancelAndJoin()
            // One cancelled before it began never takes itself out.
            running.update { if (it[id] === call) it - id else it }
        }
        forgetExternal(id)
    }

    /** Whether [id] was dropped because nobody wants it any more. */
    private suspend fun dropIfUnwanted(id: K): Boolean {
        if (strategy.isWanted(id)) return false
        return filing.withLock {
            // Unless it is wanted anew since.
            if (strategy.isWanted(id)) return@withLock false
            forget(id)
            true
        }
    }

    /** Drops all of the core's state for [id]: attempts row (WAITING with it) and silence. */
    private suspend fun forget(id: K) {
        strategy.ledger.drop(id)
        unansweredLock.withLock { unanswered.remove(id) }
        rest(id)
    }

    /**
     * A link to [deviceId] came up: ids it can answer are asked now, whatever their backoff. Its earlier silence no
     * longer counts, so that an id whose attempt at another device is under way asks this one next.
     */
    private suspend fun onLinkUp(deviceId: PeerId) {
        try {
            unansweredLock.withLock { unanswered.values.forEach { it.remove(deviceId) } }
            val ids = strategy.idsWithCandidate(deviceId)
            if (ids.isEmpty()) return
            strategy.ledger.advanceToNow(ids, ctx.clock.now())
            wake()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.warn(
                component = LogComponent.ROUTER,
                event = LogEvent.SYNC_PROCESS_FAILED,
                message = "Link-up handling failed",
                fields = mapOf("peerId" to deviceId, "error" to e.toString()),
            )
        }
    }

    private suspend fun processDue(loopScope: CoroutineScope) {
        val now = ctx.clock.now()
        val page = ctx.routerConfig.value.candidateDuePage
        val dueRows = strategy.ledger.findDue(now, limit = page)
        if (dueRows.isNotEmpty()) {
            AppLog.debug(
                component = LogComponent.ROUTER,
                event = LogEvent.SYNC_PROCESSED,
                message = "Processing due candidate requests",
                fields = mapOf("dueCount" to dueRows.size),
            )
            coroutineScope {
                dueRows.map { row ->
                    async { processDueRow(row, now, loopScope) }
                }.awaitAll()
            }
        }
        // Every processed row was moved forward (attempted, postponed or dropped), so only a
        // full page can leave more due rows behind. Waking unconditionally made the loop spin.
        if (dueRows.size == page) wake()
    }

    private suspend fun processDueRow(row: CandidateEntry<K>, now: Instant, loopScope: CoroutineScope) {
        val nextAttemptAt = now + strategy.retryDelay(row.id, row.attempts)
        // A running Call owns its row until the call ends. Postpone rather than skip: a row
        // left due would make the loop wake at once, over and over, for the whole call.
        if (row.id in running.value) {
            strategy.ledger.postpone(row.id, nextAttemptAt)
            return
        }
        // Satisfied or gone while waiting: stop asking before choosing a candidate.
        if (dropIfUnwanted(row.id)) return
        // WAITING (stored on the row): still held → sleep until it ends; expired with no
        // drop → the holder goes silent and the next candidate is asked in this same pass.
        row.waiting?.let { waiting ->
            if (now < waiting.until) {
                strategy.ledger.postpone(row.id, waiting.until)
                return
            }
            strategy.ledger.clearWaiting(row.id)
            noteSilent(row.id, waiting.device)
        }

        val exec = executor
        if (exec is AttemptExecutor.Outbox<K> && exec.strategy.attemptState(row.id) == AttemptState.Pending) {
            // The last attempt is still queued (waiting for a link).
            strategy.ledger.postpone(row.id, nextAttemptAt)
            return
        }

        val candidateDevices = candidateDevices(row.id)
        val silent = unansweredLock.withLock { unanswered[row.id]?.toSet().orEmpty() }
        val nextDevice = peerPolicy.pickNextDevice(candidateDevices, row.declined, silent)
        if (nextDevice == null) {
            // Every known candidate refused (none merely unreachable): terminal for loops
            // that say so (file requests go UNAVAILABLE); sync never terminates this way.
            val declined = strategy.ledger.declinedDevices(row.id)
            if (candidateDevices.isNotEmpty() && candidateDevices.all { it in declined } &&
                strategy.onExhausted(row.id)
            ) {
                forget(row.id)
                return
            }
            // Ask again as soon as a candidate's link comes up (onLinkUp), not after the backoff.
            if (candidateDevices.any { it !in row.declined }) linkKeeper.nudge()
            // No sendable candidate (every device declined, or none linked):
            // the id is inert, not dead. Exponential backoff keeps a dead id at ~one
            // query per interval, capped at an hour.
            strategy.ledger.recordAttempt(row.id, nextAttemptAt)
            rest(row.id)
            return
        }

        when (exec) {
            is AttemptExecutor.Outbox<K> -> runOutboxAttempt(row, nextDevice, now, nextAttemptAt, exec)
            is AttemptExecutor.Call<K> -> runCallAttempt(row, nextDevice, nextAttemptAt, exec, loopScope)
        }
    }

    private suspend fun runOutboxAttempt(
        row: CandidateEntry<K>,
        nextDevice: PeerId,
        now: Instant,
        nextAttemptAt: Instant,
        exec: AttemptExecutor.Outbox<K>,
    ) {
        val built = try {
            exec.strategy.buildAttempt(row.id, nextDevice, now)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.warn(
                component = LogComponent.ROUTER,
                event = LogEvent.SYNC_PROCESS_FAILED,
                message = "Failed to queue candidate request",
                fields = mapOf("id" to row.id, "deviceId" to nextDevice, "error" to e.toString()),
            )
            strategy.ledger.recordAttempt(row.id, nextAttemptAt)
            rest(row.id)
            return
        } ?: run {
            // Satisfied or gone while waiting: stop asking.
            forget(row.id)
            return
        }

        // First: the outcome may be back before the enqueue returns.
        _activity.update { it + (row.id to AskingState.ASKED) }
        try {
            exec.outbox.enqueueAndWake(
                built.envelope,
                nextRetryAt = now,
                tag = built.tag,
            )
            exec.strategy.afterEnqueue(row.id, built)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.warn(
                component = LogComponent.ROUTER,
                event = LogEvent.SYNC_PROCESS_FAILED,
                message = "Failed to queue candidate request",
                fields = mapOf("id" to row.id, "deviceId" to nextDevice, "error" to e.toString()),
            )
            rest(row.id)
        }
        strategy.ledger.recordAttempt(row.id, nextAttemptAt)
    }

    private suspend fun runCallAttempt(
        row: CandidateEntry<K>,
        nextDevice: PeerId,
        nextAttemptAt: Instant,
        exec: AttemptExecutor.Call<K>,
        loopScope: CoroutineScope,
    ) {
        // The call owns its row while running; record first so a crash mid-call never re-asks at once.
        strategy.ledger.recordAttempt(row.id, nextAttemptAt)
        _activity.update { it + (row.id to AskingState.ASKED) }
        // The due loop never blocks on a call: each attempt runs as a child job, bounded by
        // the call slots, and the row is postponed until that job ends.
        val call = loopScope.launch(start = CoroutineStart.LAZY) {
            val outcome = try {
                withCallSlot(exec.maxConcurrent) { runCall(exec, row, nextDevice) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.warn(
                    component = LogComponent.ROUTER,
                    event = LogEvent.SYNC_PROCESS_FAILED,
                    message = "Call attempt failed",
                    fields = mapOf("id" to row.id, "deviceId" to nextDevice, "error" to e.toString()),
                )
                null
            } finally {
                // Release the row before handling the outcome: an Unanswered/Declined outcome
                // advances it to now and wakes the due loop, which must not see the finished
                // call as still running and postpone its retry by the full backoff.
                running.update { it - row.id }
            }
            if (outcome == null) {
                rest(row.id)
                return@launch
            }
            try {
                // A drop meanwhile wins: never act on a stale outcome.
                if (dropIfUnwanted(row.id)) return@launch
                handleCallOutcome(row, nextDevice, outcome)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.warn(
                    component = LogComponent.ROUTER,
                    event = LogEvent.SYNC_PROCESS_FAILED,
                    message = "Call attempt failed",
                    fields = mapOf("id" to row.id, "deviceId" to nextDevice, "error" to e.toString()),
                )
                rest(row.id)
            }
        }
        running.update { it + (row.id to call) }
        call.start()
    }

    /** Runs [block] once fewer than [limit] calls hold a slot; the limit is read live. */
    private suspend fun <T> withCallSlot(limit: Flow<Int>, block: suspend () -> T): T {
        while (true) {
            val max = combine(activeCalls, limit) { active, max -> if (active < max) max else null }
                .filterNotNull()
                .first()
            val current = activeCalls.value
            if (current < max && activeCalls.compareAndSet(current, current + 1)) break
        }
        try {
            return block()
        } finally {
            activeCalls.update { it - 1 }
        }
    }

    /** One call; an unexpected failure counts as an unanswered attempt (logged here, once). */
    private suspend fun runCall(
        exec: AttemptExecutor.Call<K>,
        row: CandidateEntry<K>,
        nextDevice: PeerId,
    ): CallOutcome {
        return try {
            exec.run(row.id, nextDevice)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.warn(
                component = LogComponent.ROUTER,
                event = LogEvent.SYNC_PROCESS_FAILED,
                message = "Call attempt failed",
                fields = mapOf("id" to row.id, "deviceId" to nextDevice, "error" to e.toString()),
            )
            CallOutcome.Unanswered
        }
    }

    private suspend fun handleCallOutcome(row: CandidateEntry<K>, nextDevice: PeerId, outcome: CallOutcome) {
        when (outcome) {
            is CallOutcome.Satisfied -> forget(row.id)
            is CallOutcome.Declined -> onDeclined(row.id, nextDevice)
            is CallOutcome.Unanswered -> onUnanswered(row.id, nextDevice)
            // Unreachable directly: like silence, it moves on to a device not yet tried instead
            // of picking the same first-in-order device every attempt (backoff already recorded).
            is CallOutcome.NoDirectConnection -> onUnanswered(row.id, nextDevice)
        }
    }

    private suspend fun candidateDevices(id: K): List<PeerId> = strategy.candidateDevices(id).distinct()

    companion object {
        /** Whether [reason] means "this device won't serve it", as opposed to "didn't get through". */
        fun isDecline(reason: PacketNackReason): Boolean =
            reason == PacketNackReason.DECLINED || reason == PacketNackReason.UNSUPPORTED_TYPE
    }
}
