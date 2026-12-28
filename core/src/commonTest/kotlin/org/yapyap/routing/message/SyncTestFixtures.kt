package org.yapyap.routing.message


import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.yapyap.orchestrator.dag.IngestResult
import org.yapyap.orchestrator.pipeline.InboundMessagePipeline
import org.yapyap.orchestrator.store.PendingSync
import org.yapyap.orchestrator.store.PendingSyncRepository
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.SyncId
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.SyncPayload
import org.yapyap.routing.message.port.SyncPayloadProvider
import org.yapyap.routing.policy.SyncPeerPolicy
import org.yapyap.routing.router.DeviceRole

/** [InboundMessagePipeline] whose [ingestResults] can be driven manually. */
internal class FakeInboundMessagePipeline : InboundMessagePipeline {
    private val _ingestResults = MutableSharedFlow<IngestResult>(extraBufferCapacity = 64)
    override val ingestResults: Flow<IngestResult> = _ingestResults.asSharedFlow()

    fun emit(result: IngestResult): Boolean = _ingestResults.tryEmit(result)

    override fun start(scope: CoroutineScope) = Unit
}

/**
 * In-memory [PendingSyncRepository].
 *
 * [frontierOf] recomputes the requester's chainable frontier fresh on every
 * [buildSyncRequest], mirroring the real repository (which never stores knownIds).
 */
internal class FakePendingSyncRepository(
    private val frontierOf: suspend (RoomId) -> List<MessageId> = { emptyList() },
) : PendingSyncRepository {
    private val rows = linkedMapOf<SyncId, PendingSync>()
    private val mutex = Mutex()

    /** What [roomsMissingNewest] answers; the fake holds no messages to tell. */
    var missingNewest: Set<RoomId> = emptySet()
    override val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
    override suspend fun roomsMissingNewest(): Set<RoomId> = missingNewest

    // Test-only concurrency: multithreaded tests (Dispatchers.Default
    // background loops racing the test thread) must not CME on iteration.
    // (Mutex import kept for the withLock calls below.)

    override suspend fun insertSync(
        syncId: SyncId,
        roomId: RoomId,
        targetMessageId: MessageId,
        candidateAccounts: List<AccountId>,
    ) = mutex.withLock {
        if (rows.values.none { it.roomId == roomId && it.targetMessageId == targetMessageId }) {
            rows[syncId] = PendingSync(syncId, roomId, targetMessageId, candidateAccounts.distinct())
        }
    }

    override suspend fun deleteSync(syncId: SyncId) {
        mutex.withLock { rows.remove(syncId) }
    }

    override suspend fun buildSyncRequest(syncId: SyncId): SyncPayload.Request? {
        // Snapshot under lock, then build outside it: frontierOf is caller
        // code and must never run under this mutex (non-reentrant).
        val row = mutex.withLock { rows[syncId] } ?: return null
        return SyncPayload.Request(
            roomId = row.roomId,
            syncId = syncId,
            missingIds = listOf(row.targetMessageId),
            knownIds = frontierOf(row.roomId),
        )
    }

    override suspend fun candidateAccounts(syncId: SyncId): List<AccountId> =
        mutex.withLock { rows[syncId]?.candidateAccounts.orEmpty() }

    override suspend fun syncIdsWithCandidate(accountId: AccountId): List<SyncId> =
        mutex.withLock { rows.values.filter { accountId in it.candidateAccounts }.map { it.syncId } }

    override suspend fun syncIdsInRoom(roomId: RoomId): List<SyncId> =
        mutex.withLock { rows.values.filter { it.roomId == roomId }.map { it.syncId } }

    override suspend fun allSyncIds(): List<SyncId> = mutex.withLock { rows.keys.toList() }

    override suspend fun addCandidateAccounts(syncId: SyncId, accountIds: List<AccountId>) {
        mutex.withLock {
            rows[syncId]?.let {
                rows[syncId] = it.copy(candidateAccounts = (it.candidateAccounts + accountIds).distinct())
            }
        }
    }

    override suspend fun appendCandidateAccountsForRoom(roomId: RoomId, accountIds: List<AccountId>) =
        mutex.withLock {
            rows.values.filter { it.roomId == roomId }.forEach { row ->
                rows[row.syncId] = row.copy(candidateAccounts = (row.candidateAccounts + accountIds).distinct())
            }
        }

    override suspend fun findSyncByTarget(roomId: RoomId, targetMessageId: MessageId): PendingSync? =
        mutex.withLock { rows.values.firstOrNull { it.roomId == roomId && it.targetMessageId == targetMessageId } }

    suspend fun all(): List<PendingSync> = mutex.withLock { rows.values.toList() }
}

/**
 * [SyncPayloadProvider] over a [FakePendingSyncRepository] (requests and candidates), serving a
 * configurable batch of messages and recording what was asked for.
 */
internal class RecordingSyncPayloadProvider(
    var messages: List<DagPayload> = emptyList(),
    private val pending: PendingSyncRepository = FakePendingSyncRepository(),
) : SyncPayloadProvider {
    val requests = mutableListOf<SyncPayload.Request>()
    val requesters = mutableListOf<AccountId>()

    override suspend fun syncRequest(syncId: SyncId): SyncPayload.Request? = pending.buildSyncRequest(syncId)

    override suspend fun syncCandidates(syncId: SyncId): List<AccountId> = pending.candidateAccounts(syncId)

    override suspend fun syncsWithCandidate(account: AccountId): List<SyncId> = pending.syncIdsWithCandidate(account)

    override suspend fun serveSync(request: SyncPayload.Request, requester: AccountId, requesterRole: DeviceRole): List<DagPayload> {
        requests.add(request)
        requesters.add(requester)
        return messages
    }
}

/** [SyncPeerPolicy] that always returns a fixed device (or null when not set). */
internal class FixedSyncPeerPolicy(
    var nextDevice: PeerId? = null,
) : SyncPeerPolicy {
    override fun pickNextDevice(candidates: List<PeerId>, declined: Set<PeerId>, unanswered: Set<PeerId>): PeerId? =
        nextDevice
}
