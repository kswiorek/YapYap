package org.yapyap.orchestrator.read

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import org.yapyap.orchestrator.runtime.message.ReadPosition
import org.yapyap.persistence.Read_tips
import org.yapyap.persistence.YapYapDatabase
import org.yapyap.persistence.databaseDispatcher
import org.yapyap.protocol.RoomId

/**
 * What the account has read of a room. [baselineKnown]: whether that includes what it had read before this device
 * existed; until then that is not known, and this device can only guess.
 */
internal data class StoredReadPosition(val position: ReadPosition, val baselineKnown: Boolean) {
    companion object {
        val NOTHING = StoredReadPosition(ReadPosition.NOTHING, baselineKnown = false)
    }
}

/** What the account has read of each room (orchestrator-owned; [ReadPositions] is the only writer). */
internal interface ReadTipStore {
    /** The read position of [roomId]; [StoredReadPosition.NOTHING] when nothing is stored of it. */
    suspend fun position(roomId: RoomId): StoredReadPosition

    /** Every stored position. */
    suspend fun positions(): Map<RoomId, StoredReadPosition>

    suspend fun replace(roomId: RoomId, position: StoredReadPosition)
}

internal class DefaultReadTipStore(
    private val database: YapYapDatabase,
    private val dbDispatcher: CoroutineDispatcher = databaseDispatcher,
) : ReadTipStore {

    private val queries = database.readTipQueries

    override suspend fun position(roomId: RoomId): StoredReadPosition =
        withContext(dbDispatcher) { positionOf(queries.selectReadTips(roomId).executeAsList()) }

    override suspend fun positions(): Map<RoomId, StoredReadPosition> =
        withContext(dbDispatcher) {
            queries.selectAllReadTips().executeAsList().groupBy { it.room_id }.mapValues { (_, rows) -> positionOf(rows) }
        }

    override suspend fun replace(roomId: RoomId, position: StoredReadPosition) {
        val (tips, single) = position.position
        withContext(dbDispatcher) {
            database.transaction {
                queries.deleteReadTips(roomId)
                tips.forEach { queries.insertReadTip(roomId, it, covers_ancestry = true, position.baselineKnown) }
                (single - tips).forEach { queries.insertReadTip(roomId, it, covers_ancestry = false, position.baselineKnown) }
            }
        }
    }

    private fun positionOf(rows: List<Read_tips>): StoredReadPosition {
        val (tips, single) = rows.partition { it.covers_ancestry }
        return StoredReadPosition(
            ReadPosition(tips.map { it.message_id }.toSet(), single.map { it.message_id }.toSet()),
            baselineKnown = rows.any { it.baseline_known },
        )
    }
}
