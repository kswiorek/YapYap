package org.yapyap.orchestrator.file

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withContext
import org.yapyap.persistence.Pending_file_pulls
import org.yapyap.persistence.YapYapDatabase
import org.yapyap.persistence.databaseDispatcher
import org.yapyap.protocol.FileId
import kotlin.time.Instant

/** Trigger state of one wanted file (design §9): PENDING until every candidate declines. */
public enum class PendingFilePullStatus {
    PENDING,
    UNAVAILABLE,
}

internal data class PendingFilePull(
    val fileId: FileId,
    val status: PendingFilePullStatus,
    val updatedAt: Instant,
)

/** Read-only view of `pending_file_pulls`, for the receive engine's admission check. */
internal interface PendingFilePullReader {
    suspend fun find(fileId: FileId): PendingFilePull?
}

/**
 * Owner of `pending_file_pulls` (guide §4): the user-facing trigger state only. When an ask
 * runs is routing's (`file_pull_attempts`); this row never schedules.
 */
internal interface PendingFilePullStore : PendingFilePullReader {
    /** Inserts or re-arms [fileId] as PENDING (a new message re-arms UNAVAILABLE). */
    suspend fun upsertPending(fileId: FileId, now: Instant)
    suspend fun setUnavailable(fileId: FileId, now: Instant)
    suspend fun drop(fileId: FileId)

    /** Every PENDING row: the coordinator re-arms them each pass; routing owns their schedule. */
    suspend fun pending(): List<PendingFilePull>
}

internal class DefaultPendingFilePullStore(
    database: YapYapDatabase,
    private val dbDispatcher: CoroutineDispatcher = databaseDispatcher,
) : PendingFilePullStore, FileChanges {
    private val queries = database.pendingFilePullQueries
    private val feed = MutableSharedFlow<FileId>(extraBufferCapacity = Int.MAX_VALUE)
    override val changes: Flow<FileId> = feed.asSharedFlow()

    override suspend fun upsertPending(fileId: FileId, now: Instant) {
        withContext(dbDispatcher) {
            queries.insertPendingFilePull(fileId, PendingFilePullStatus.PENDING, now)
        }
        feed.tryEmit(fileId)
    }

    override suspend fun find(fileId: FileId): PendingFilePull? = withContext(dbDispatcher) {
        queries.selectPendingFilePullById(fileId).executeAsOneOrNull()?.toRow()
    }

    override suspend fun setUnavailable(fileId: FileId, now: Instant) {
        withContext(dbDispatcher) {
            queries.updatePendingFilePullStatus(PendingFilePullStatus.UNAVAILABLE, now, fileId)
        }
        feed.tryEmit(fileId)
    }

    override suspend fun drop(fileId: FileId) {
        withContext(dbDispatcher) {
            queries.deletePendingFilePull(fileId)
        }
        feed.tryEmit(fileId)
    }

    override suspend fun pending(): List<PendingFilePull> = withContext(dbDispatcher) {
        queries.selectPendingFilePulls().executeAsList().map { it.toRow() }
    }

    private fun Pending_file_pulls.toRow(): PendingFilePull = PendingFilePull(
        fileId = file_id,
        status = status,
        updatedAt = updated_at,
    )
}
