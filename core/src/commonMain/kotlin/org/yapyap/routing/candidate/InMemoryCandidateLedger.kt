package org.yapyap.routing.candidate

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.yapyap.protocol.PeerId
import kotlin.time.Instant

/** A [CandidateLedger] for asking that need not survive a restart, or that its owner rebuilds at start. */
internal class InMemoryCandidateLedger<K> : CandidateLedger<K> {
    private data class Row(
        val nextAttemptAt: Instant,
        val attempts: Int = 0,
        val declined: Set<PeerId> = emptySet(),
        val waiting: CandidateWaiting? = null,
    )

    private val lock = Mutex()
    private val rows = LinkedHashMap<K, Row>()

    private suspend fun edit(id: K, change: (Row) -> Row) = lock.withLock {
        rows[id]?.let { rows[id] = change(it) }
        Unit
    }

    override suspend fun start(id: K, firstAttemptAt: Instant) = lock.withLock {
        if (id !in rows) rows[id] = Row(firstAttemptAt)
    }

    override suspend fun drop(id: K) = lock.withLock {
        rows.remove(id)
        Unit
    }

    override suspend fun earliestDueAt(): Instant? = lock.withLock { rows.values.minOfOrNull { it.nextAttemptAt } }

    override suspend fun findDue(now: Instant, limit: Int): List<CandidateEntry<K>> = lock.withLock {
        rows.entries.filter { it.value.nextAttemptAt <= now }
            .sortedBy { it.value.nextAttemptAt }
            .take(limit)
            .map { (id, row) -> CandidateEntry(id, row.attempts, row.declined, row.waiting) }
    }

    override suspend fun recordAttempt(id: K, nextAttemptAt: Instant) =
        edit(id) { it.copy(attempts = it.attempts + 1, nextAttemptAt = nextAttemptAt) }

    override suspend fun postpone(id: K, nextAttemptAt: Instant) = edit(id) { it.copy(nextAttemptAt = nextAttemptAt) }

    override suspend fun advanceToNow(ids: Collection<K>, now: Instant) =
        ids.forEach { id -> edit(id) { it.copy(nextAttemptAt = minOf(it.nextAttemptAt, now)) } }

    override suspend fun declinedDevices(id: K): Set<PeerId> = lock.withLock { rows[id]?.declined.orEmpty() }

    override suspend fun addDeclined(id: K, device: PeerId) = edit(id) { it.copy(declined = it.declined + device) }

    override suspend fun removeDeclined(id: K, devices: Collection<PeerId>) =
        edit(id) { it.copy(declined = it.declined - devices.toSet()) }

    override suspend fun setWaiting(id: K, device: PeerId, until: Instant) =
        edit(id) { it.copy(waiting = CandidateWaiting(device, until)) }

    override suspend fun clearWaiting(id: K) = edit(id) { it.copy(waiting = null) }

    /** The device [id] is WAITING for, or null. */
    suspend fun waitingFor(id: K): PeerId? = lock.withLock { rows[id]?.waiting?.device }
}
