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
        withContext(dbDispatcher) {
            database.transactionWithResult {
                val baselineKnown = queries.selectReadPosition(roomId).executeAsOneOrNull()
                    ?: return@transactionWithResult StoredReadPosition.NOTHING
                StoredReadPosition(positionOf(queries.selectReadTips(roomId).executeAsList()), baselineKnown)
            }
        }

    override suspend fun positions(): Map<RoomId, StoredReadPosition> =
        withContext(dbDispatcher) {
            database.transactionWithResult {
                val tips = queries.selectAllReadTips().executeAsList().groupBy { it.room_id }
                queries.selectAllReadPositions().executeAsList().associate {
                    it.room_id to StoredReadPosition(positionOf(tips[it.room_id].orEmpty()), it.baseline_known)
                }
            }
        }

    override suspend fun replace(roomId: RoomId, position: StoredReadPosition) {
        val (tips, partial, holes) = position.position
        withContext(dbDispatcher) {
            database.transaction {
                queries.upsertReadPosition(roomId, position.baselineKnown)
                queries.deleteReadTips(roomId)
                tips.forEach { queries.insertReadTip(roomId, it, ReadTipKind.TIP.name) }
                partial.forEach { queries.insertReadTip(roomId, it, ReadTipKind.PARTIAL.name) }
                holes.forEach { queries.insertReadTip(roomId, it, ReadTipKind.HOLE.name) }
            }
        }
    }

    private fun positionOf(rows: List<Read_tips>): ReadPosition {
        fun of(kind: ReadTipKind) = rows.filter { it.kind == kind.name }.map { it.message_id }.toSet()
        return ReadPosition(of(ReadTipKind.TIP), of(ReadTipKind.PARTIAL), of(ReadTipKind.HOLE))
    }
}

/** The part of a [ReadPosition] a stored message id belongs to; the names are stored. */
internal enum class ReadTipKind { TIP, PARTIAL, HOLE }
