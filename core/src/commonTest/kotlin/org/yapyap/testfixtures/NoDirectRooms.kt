package org.yapyap.testfixtures

import org.yapyap.orchestrator.dag.DirectPair
import org.yapyap.orchestrator.dag.DirectRooms
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId

/** A pair directory that knows no `DIRECT` room: for tests whose rooms are never DMs. */
internal object NoDirectRooms : DirectRooms {
    override suspend fun pairOf(roomId: RoomId): DirectPair? = null

    override suspend fun roomWith(other: AccountId): RoomId? = null
}
