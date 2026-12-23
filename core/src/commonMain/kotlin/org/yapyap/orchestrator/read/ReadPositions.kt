package org.yapyap.orchestrator.read

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.yapyap.orchestrator.runtime.message.ReadPosition
import org.yapyap.protocol.MAX_WIRE_ID_LIST
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.ReadStatePayload
import org.yapyap.routing.message.port.ReadStateIntake

/**
 * The account's read position in each room, and the one writer of it. Reading here and read state from the account's
 * other devices only ever add to a position, so the order they come in doesn't matter.
 */
internal class ReadPositions(
    private val store: ReadTipStore,
    private val walk: UnreadWalk,
) : ReadStateIntake {
    private val mutex = Mutex()

    private val receivedFlow = MutableSharedFlow<RoomId>(extraBufferCapacity = 64)

    /** The rooms whose position another device of the account moved on. */
    val received: Flow<RoomId> = receivedFlow.asSharedFlow()

    suspend fun position(roomId: RoomId): StoredReadPosition = store.position(roomId)

    suspend fun positions(): Map<RoomId, StoredReadPosition> = store.positions()

    /** Puts what [advance] makes of the position of [roomId] in its place; false when that is the same. */
    suspend fun advance(roomId: RoomId, advance: suspend (ReadPosition) -> ReadPosition): Boolean =
        update(roomId) { it.copy(position = advance(it.position)) }

    override suspend fun receive(state: ReadStatePayload) {
        for (room in state.rooms) {
            // Nothing in GLOBAL is read by a user.
            if (room.roomId == RoomId.GLOBAL) continue
            val changed = update(room.roomId) { (current, _) ->
                StoredReadPosition(current.copy(tips = joined(room.roomId, current.tips, room.tips)), baselineKnown = true)
            }
            if (changed) receivedFlow.emit(room.roomId)
        }
    }

    /** Both sets of tips as one, without what others of them cover, and never more than one device may send another. */
    private suspend fun joined(roomId: RoomId, own: Set<MessageId>, received: List<MessageId>): Set<MessageId> {
        val all = own + received
        return if (all == own) own else walk.withoutAncestors(roomId, all).take(MAX_WIRE_ID_LIST).toSet()
    }

    private suspend fun update(
        roomId: RoomId,
        change: suspend (StoredReadPosition) -> StoredReadPosition,
    ): Boolean = mutex.withLock {
        val before = store.position(roomId)
        val after = change(before)
        if (after == before) return false
        store.replace(roomId, after)
        true
    }
}
