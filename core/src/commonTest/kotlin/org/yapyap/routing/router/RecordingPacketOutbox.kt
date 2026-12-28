package org.yapyap.routing.router

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.BinaryEnvelope
import org.yapyap.routing.store.DueOutboxRow
import org.yapyap.routing.store.OutboxEntry
import org.yapyap.routing.store.OutboxTag
import org.yapyap.routing.store.PacketOutbox
import org.yapyap.routing.store.PushWakeMark
import org.yapyap.routing.store.RelayBackup
import org.yapyap.routing.store.RetryClass
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** The [real] outbox, keeping what was asked of it; the rows and their rules stay the real ones. Safe across threads. */
internal class RecordingPacketOutbox(private val real: PacketOutbox) : PacketOutbox by real {
    private val enqueuedLog = MutableStateFlow<List<BinaryEnvelope>>(emptyList())
    private val removedLog = MutableStateFlow<List<Uuid>>(emptyList())
    private val dueSetLog = MutableStateFlow<List<Pair<PeerId, Instant>>>(emptyList())
    private val attemptLog = MutableStateFlow<List<Uuid>>(emptyList())
    private val loadLog = MutableStateFlow<List<Uuid>>(emptyList())
    private val duePasses = MutableStateFlow(0)
    private val deferredLog = MutableStateFlow<List<Uuid>>(emptyList())

    /** Every envelope ever stored, kept after its row left. */
    val enqueued: List<BinaryEnvelope> get() = enqueuedLog.value
    val removeCalls: List<Uuid> get() = removedLog.value
    val setDueForTargetCalls: List<Pair<PeerId, Instant>> get() = dueSetLog.value
    val recordAttemptCalls: List<Uuid> get() = attemptLog.value
    val getByPacketIdCalls: List<Uuid> get() = loadLog.value
    val listDueIdsCalls: Int get() = duePasses.value

    /** The first stored envelope that matches, waiting for it if there is none yet. */
    suspend fun awaitEnqueued(predicate: (BinaryEnvelope) -> Boolean = { true }): BinaryEnvelope =
        enqueuedLog.first { log -> log.any(predicate) }.first(predicate)

    suspend fun awaitRemoved(packetId: Uuid) {
        removedLog.first { packetId in it }
    }

    suspend fun awaitAttempts(count: Int) {
        attemptLog.first { it.size >= count }
    }

    /** Waits until the row was put off without counting an attempt, e.g. because its target has no link. */
    suspend fun awaitDeferred(packetId: Uuid) {
        deferredLog.first { packetId in it }
    }

    /** The row as it is now, without counting as a load. */
    suspend fun row(packetId: Uuid): OutboxEntry? = real.getByPacketId(packetId)

    override suspend fun enqueue(
        envelope: BinaryEnvelope,
        nextRetryAt: Instant,
        targetEndpoint: TorEndpoint?,
        relayBackup: RelayBackup,
        pushWake: PushWakeMark,
        tag: OutboxTag?,
        retryClass: RetryClass,
    ) {
        real.enqueue(envelope, nextRetryAt, targetEndpoint, relayBackup, pushWake, tag, retryClass)
        enqueuedLog.update { it + envelope }
    }

    override suspend fun enqueueRelayCopy(envelope: BinaryEnvelope, nextRetryAt: Instant, budgetBytes: Long): Boolean =
        real.enqueueRelayCopy(envelope, nextRetryAt, budgetBytes).also { stored ->
            if (stored) enqueuedLog.update { it + envelope }
        }

    override suspend fun remove(packetId: Uuid): OutboxEntry? =
        real.remove(packetId).also { removedLog.update { it + packetId } }

    override suspend fun setDueForTarget(target: PeerId, nextRetryAt: Instant) {
        dueSetLog.update { it + (target to nextRetryAt) }
        real.setDueForTarget(target, nextRetryAt)
    }

    override suspend fun recordAttempt(packetId: Uuid, nextRetryAt: Instant, at: Instant) {
        real.recordAttempt(packetId, nextRetryAt, at)
        attemptLog.update { it + packetId }
    }

    override suspend fun deferRetry(packetId: Uuid, nextRetryAt: Instant) {
        real.deferRetry(packetId, nextRetryAt)
        deferredLog.update { it + packetId }
    }

    override suspend fun getByPacketId(packetId: Uuid): OutboxEntry? {
        loadLog.update { it + packetId }
        return real.getByPacketId(packetId)
    }

    override suspend fun listDueIds(
        now: Instant,
        nonFileLimit: Int,
        fileLimit: Int,
        excludeTargets: Collection<PeerId>,
    ): List<DueOutboxRow> {
        duePasses.update { it + 1 }
        return real.listDueIds(now, nonFileLimit, fileLimit, excludeTargets)
    }
}
