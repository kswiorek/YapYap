package org.yapyap.testfixtures

import org.yapyap.orchestrator.dag.DirectPair
import org.yapyap.orchestrator.dag.DirectRooms
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId
import kotlin.uuid.Uuid

/** A directory that knows no `DIRECT` or `SELF` room: for tests whose rooms are never one. */
internal object NoDirectRooms : DirectRooms {
    override suspend fun pairOf(roomId: RoomId): DirectPair? = null

    override suspend fun roomWith(other: AccountId): RoomId? = null

    override suspend fun membersOf(roomId: RoomId): Set<AccountId>? = null

    override suspend fun selfRoom(): RoomId = SELF_ROOM

    /** An id no test's room has. */
    private val SELF_ROOM = RoomId(Uuid.random())
}
