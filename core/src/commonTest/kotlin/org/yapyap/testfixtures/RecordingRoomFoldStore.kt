package org.yapyap.testfixtures

import org.yapyap.orchestrator.store.RoomMember
import org.yapyap.orchestrator.store.RoomSettings
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId

/** The in-memory room-row half of a fold commit; what `DefaultRoomRepository.commitFoldNow` does on a real database. */
internal interface RoomFoldRowsSink {
    suspend fun commitFold(
        roomId: RoomId,
        name: String,
        type: RoomType,
        spaceId: SpaceId?,
        settings: RoomSettings,
        members: Collection<RoomMember>,
        boundaries: Map<Pair<AccountId, AccessBit>, MessageId>,
    )
}
