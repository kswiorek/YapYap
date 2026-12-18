package org.yapyap.orchestrator.sync

import org.yapyap.orchestrator.store.MessageRepository
import org.yapyap.orchestrator.store.RoomRepository
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MAX_PING_ROOMS
import org.yapyap.protocol.MAX_WIRE_ID_LIST
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.routing.message.port.FrontierSnapshotProvider
import org.yapyap.routing.router.DeviceRole

internal class DefaultFrontierSnapshotProvider(
    private val roomRepository: RoomRepository,
    private val messageRepository: MessageRepository,
    private val visibility: RoomVisibility,
    private val localDeviceId: PeerId,
) : FrontierSnapshotProvider {
    override suspend fun latestRoomFrontiers(
        account: AccountId,
        role: DeviceRole,
    ): List<Pair<RoomId, List<MessageId>>> {
        // Shared rooms only: advertise a room iff both sides are ACTIVE members.
        // A converged removed member stops advertising the room — which is what
        // self-extinguishes the ping-contradiction re-push loop (docs/room
        // events.md §6). GLOBAL is unaffected: the local account is ACTIVE there.
        // The one exception is a DM whose other account this one blocks: it is pinged with the frontier of what it
        // may see, as if nothing happened (docs/friends/friends.md §4.6); the visibility scope tells which is which.
        // A relay holds the global chain only: told of a room, it would create its row and sync it.
        val own = roomRepository.roomsOfPeer(localDeviceId).toSet()
            .let { rooms -> if (role == DeviceRole.RELAY) rooms.filter { it == RoomId.GLOBAL }.toSet() else rooms }
        val frontiers = mutableListOf<Pair<RoomId, List<MessageId>>>()
        for (roomId in roomRepository.roomsOfAccount(account)) {
            if (frontiers.size == MAX_PING_ROOMS) break
            if (roomId !in own) continue
            val tips = when (val scope = visibility.scope(roomId, account)) {
                VisibilityScope.All -> messageRepository.findRoomFrontier(roomId)
                is VisibilityScope.Except -> messageRepository.findRoomFrontier(roomId, scope.blockNode)
                is VisibilityScope.UpTo, VisibilityScope.None -> continue
            }
            frontiers += roomId to tips.map { it.payload.messageId }.take(MAX_WIRE_ID_LIST)
        }
        return frontiers
    }
}
