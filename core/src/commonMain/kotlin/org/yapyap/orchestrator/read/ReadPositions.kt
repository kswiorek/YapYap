package org.yapyap.orchestrator.read

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.yapyap.orchestrator.runtime.message.ReadPosition
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.ReadStatePayload
import org.yapyap.routing.message.port.ReadStateIntake

/**
 * The account's read position in each room, and the one writer of it. Reading here and read state from the account's
 * other devices only ever add to a position, so the order they come in doesn't matter.
 */
internal class ReadPositions(private val store: ReadTipStore) : ReadStateIntake {
    private val mutex = Mutex()
    private val receivedRooms = Channel<RoomId>(Channel.UNLIMITED)

    /** The rooms whose position another device of the account moved on. One consumer; kept until it collects. */
    val received: Flow<RoomId> = receivedRooms.receiveAsFlow()

    suspend fun position(roomId: RoomId): StoredReadPosition = store.position(roomId)

    suspend fun positions(): Map<RoomId, StoredReadPosition> = store.positions()

    /**
     * Puts what [advance] makes of the position of [roomId] in its place; false when that is the same. [advance] may
     * take long and runs again when the position changed meanwhile, so it holds up nothing.
     */
    suspend fun advance(roomId: RoomId, advance: suspend (ReadPosition) -> ReadPosition): Boolean {
        while (true) {
            val before = store.position(roomId)
            val after = before.copy(position = advance(before.position))
            if (after == before) return false
            val replaced = mutex.withLock {
                (store.position(roomId) == before).also { if (it) store.replace(roomId, after) }
            }
            if (replaced) return true
        }
    }

    /** Only stores what was received: the router handles nothing else meanwhile. */
    override suspend fun receive(state: ReadStatePayload) {
        for (room in state.rooms) {
            // Nothing in GLOBAL is read by a user.
            if (room.roomId == RoomId.GLOBAL) continue
            val changed = mutex.withLock {
                val before = store.position(room.roomId)
                val after = StoredReadPosition(
                    before.position.copy(tips = before.position.tips + room.tips),
                    baselineKnown = before.baselineKnown || room.baselineKnown,
                )
                (after != before).also { if (it) store.replace(room.roomId, after) }
            }
            if (changed) receivedRooms.trySend(room.roomId)
        }
    }
}
