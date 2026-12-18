package org.yapyap.orchestrator.sync

import org.yapyap.orchestrator.dag.DirectRooms
import org.yapyap.orchestrator.store.MessageRepository
import org.yapyap.orchestrator.store.StoredMessage
import org.yapyap.orchestrator.store.RoomRepository
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MAX_PING_ROOMS
import org.yapyap.protocol.MAX_WIRE_ID_LIST
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.routing.message.port.FrontierSnapshotProvider

internal class DefaultFrontierSnapshotProvider(
    private val roomRepository: RoomRepository,
    private val messageRepository: MessageRepository,
    private val visibility: RoomVisibility,
    private val directRooms: DirectRooms,
    private val localDeviceId: PeerId,
) : FrontierSnapshotProvider {
    override suspend fun latestRoomFrontiers(account: AccountId): List<Pair<RoomId, List<MessageId>>> {
        // Shared rooms only: advertise a room iff both sides are ACTIVE members.
        // A converged removed member stops advertising the room — which is what
        // self-extinguishes the ping-contradiction re-push loop (docs/room
        // events.md §6). GLOBAL is unaffected: the local account is ACTIVE there.
        // The one exception is a DM whose other account this one blocks: it is pinged with the frontier of what it
        // may see, as if nothing happened (docs/friends/friends.md §4.6).
        val own = roomRepository.roomsOfPeer(localDeviceId).toSet()
        val shared = roomRepository.roomsOfAccount(account).filter { it in own }.take(MAX_PING_ROOMS)
        val frontiers = shared.map { roomId -> roomId to messageRepository.findRoomFrontier(roomId) }
        return (frontiers + listOfNotNull(blockedDirectFrontier(account, own)))
            .take(MAX_PING_ROOMS)
            .map { (roomId, tips) -> roomId to tips.map { it.payload.messageId }.take(MAX_WIRE_ID_LIST) }
    }

    private suspend fun blockedDirectFrontier(account: AccountId, own: Set<RoomId>): Pair<RoomId, List<StoredMessage>>? {
        val direct = directRooms.roomWith(account)?.takeIf { it in own } ?: return null
        val scope = visibility.scope(direct, account) as? VisibilityScope.Except ?: return null
        return direct to messageRepository.findRoomFrontierExcluding(direct, scope.blockNode)
    }
}
