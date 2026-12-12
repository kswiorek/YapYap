package org.yapyap.orchestrator.runtime.room

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.yapyap.crypto.identity.LocalIdentity
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.orchestrator.dag.DagEngine
import org.yapyap.orchestrator.dag.DagException
import org.yapyap.orchestrator.dag.RoomCreatedDraft
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.fold.room.RoomEventProjector
import org.yapyap.orchestrator.identity.IdentityReader
import org.yapyap.orchestrator.pipeline.InboundMessagePipeline
import org.yapyap.orchestrator.space.SpaceViewReader
import org.yapyap.orchestrator.store.MessageRepository
import org.yapyap.orchestrator.store.Room
import org.yapyap.orchestrator.store.RoomMember
import org.yapyap.orchestrator.store.RoomRepository
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType

/**
 * GUI-facing room management over the room-event projector's publish path.
 * Creation publishes the `RoomCreated` genesis; membership ops publish the
 * admin events. Every op pre-checks against our own projection (refusals are
 * values); the fold ignores invalid events regardless, so a revocation race
 * degrades to a no-op publish, never a fork. Infra failures throw.
 */
internal class DefaultRoomService(
    private val projector: RoomEventProjector,
    private val roomRepository: RoomRepository,
    private val messageRepository: MessageRepository,
    private val pipeline: InboundMessagePipeline,
    private val dagEngine: DagEngine,
    private val identityReader: IdentityReader,
    private val localIdentity: LocalIdentity,
    private val spaceViews: SpaceViewReader,
) : RoomService {

    private val _rooms = MutableStateFlow<List<RoomDetails>>(emptyList())
    override val rooms: StateFlow<List<RoomDetails>> = _rooms.asStateFlow()

    private var collectJob: Job? = null

    fun start(scope: CoroutineScope) {
        if (collectJob?.isActive == true) return
        collectJob = scope.launch {
            refreshRooms()
            launch { projector.stateChanges.collect { refreshRooms() } }
            // An UNSUPPORTED node is never folded, so the projector says nothing when one arrives or is
            // judged again: the newer-content flag follows the verdicts directly.
            launch {
                pipeline.ingestResults.collect { result ->
                    if (result.payload.roomId != RoomId.GLOBAL &&
                        result.verificationState == VerificationState.UNSUPPORTED
                    ) {
                        refreshRooms()
                    }
                }
            }
            launch {
                dagEngine.verificationStateChanges.collect { change ->
                    if (change.roomId != RoomId.GLOBAL &&
                        (change.fromState == VerificationState.UNSUPPORTED || change.toState == VerificationState.UNSUPPORTED)
                    ) {
                        refreshRooms()
                    }
                }
            }
        }
    }

    fun stop() {
        collectJob?.cancel()
        collectJob = null
    }

    /**
     * Standalone rooms only: the rooms linked to a space belong to the space, and its control room is never a chat.
     * A room that claims a space whose control room is here but does not link it is standalone (the link rule).
     */
    private suspend fun refreshRooms() {
        _rooms.value = roomRepository.allChatRoomIds().mapNotNull { roomId ->
            val record = roomRepository.roomOf(roomId)?.takeIf { isStandalone(it) }
            record?.let { detailsOf(it) }?.takeIf { it.type != RoomType.UNKNOWN }
        }
    }

    /**
     * A room claiming a space whose control room is not committed here yet is a space room still arriving (a join
     * whose control history is in flight): it is listed nowhere until the control room links it.
     */
    private suspend fun isStandalone(room: Room): Boolean {
        val spaceId = room.spaceId ?: return true
        return spaceViews.control(spaceId) != null && !spaceViews.isLinked(room)
    }

    override suspend fun room(roomId: RoomId): RoomDetails? = roomRepository.roomOf(roomId)?.let { detailsOf(it) }

    private suspend fun detailsOf(record: Room): RoomDetails? {
        if (record.type == RoomType.SPACE_CONTROL) return null
        val roomId = record.roomId
        val members = roomRepository.memberStatusesOfRoom(roomId)
            .map { RoomMemberView(it.accountId, it.role, it.status) }
        val own = roomRepository.memberRowOf(roomId, localIdentity.getLocalAccountId())
        return RoomDetails(
            roomId = roomId,
            name = record.name,
            type = record.type,
            members = members,
            accessBits = own?.accessBits.orEmpty(),
            hasNewerContent = messageRepository.hasUnsupported(roomId),
        )
    }

    override suspend fun createRoom(name: String?, members: Set<AccountId>): CreateRoomResult {
        if (members.isEmpty()) return CreateRoomResult.Refused(CreateRoomRefusal.EMPTY_MEMBERS)
        val local = localIdentity.getLocalAccountId()
        val full = members + local
        for (member in full) {
            if (identityReader.getAccountIdentity(member) == null) {
                return CreateRoomResult.Refused(CreateRoomRefusal.UNKNOWN_MEMBER)
            }
        }
        val roomName = name?.trim().orEmpty()
        val roomId = projector.publishRoomCreated(RoomCreatedDraft(full, roomName, RoomType.TEXT_CHANNEL))
        refreshRooms()
        return CreateRoomResult.Created(roomId)
    }

    override suspend fun addMember(roomId: RoomId, target: AccountId): RoomEventOutcome {
        if (roomRepository.roomOf(roomId) == null) {
            return RoomEventOutcome.Refused(RoomEventRefusal.RoomNotFound)
        }
        checkAdmin(roomId)?.let { return it }
        if (identityReader.getAccountIdentity(target) == null) {
            return RoomEventOutcome.Refused(RoomEventRefusal.UnknownMember)
        }
        return publish { projector.publishMemberAdd(roomId, target) }
    }

    private suspend fun verifyAccount(roomId: RoomId, target: AccountId): RoomEventOutcome? {
        val targetRow = roomRepository.memberRowOf(roomId, target)
        if (targetRow?.status != RoomMemberStatus.ACTIVE) {
            return RoomEventOutcome.Refused(RoomEventRefusal.NotMember)
        }
        if (targetRow.role == RoomMemberRole.OWNER) {
            return RoomEventOutcome.Refused(RoomEventRefusal.OwnerIrrevocable)
        }
        return null
    }

    override suspend fun removeMember(roomId: RoomId, target: AccountId): RoomEventOutcome {
        if (roomRepository.roomOf(roomId) == null) {
            return RoomEventOutcome.Refused(RoomEventRefusal.RoomNotFound)
        }
        checkAdmin(roomId)?.let { return it }
        verifyAccount(roomId, target)?.let { return it }
        return publish { projector.publishMemberRemove(roomId, target) }
    }

    override suspend fun grantAdmin(roomId: RoomId, target: AccountId): RoomEventOutcome {
        if (roomRepository.roomOf(roomId) == null) {
            return RoomEventOutcome.Refused(RoomEventRefusal.RoomNotFound)
        }
        checkAdmin(roomId)?.let { return it }
        verifyAccount(roomId, target)?.let { return it }
        return publish { projector.publishAddAdmin(roomId, target) }
    }

    override suspend fun revokeAdmin(roomId: RoomId, target: AccountId): RoomEventOutcome {
        if (roomRepository.roomOf(roomId) == null) {
            return RoomEventOutcome.Refused(RoomEventRefusal.RoomNotFound)
        }
        checkAdmin(roomId)?.let { return it }
        verifyAccount(roomId, target)?.let { return it }
        return publish { projector.publishRemoveAdmin(roomId, target) }
    }

    override suspend fun leaveRoom(roomId: RoomId, successorAccountId: AccountId?): RoomEventOutcome {
        val record = roomRepository.roomOf(roomId)
            ?: return RoomEventOutcome.Refused(RoomEventRefusal.RoomNotFound)
        if (spaceViews.isLinked(record)) return RoomEventOutcome.Refused(RoomEventRefusal.SpaceRoom)
        val local = localIdentity.getLocalAccountId()
        val self = roomRepository.memberRowOf(roomId, local)
            ?.takeIf { it.status == RoomMemberStatus.ACTIVE }
            ?: return RoomEventOutcome.Refused(RoomEventRefusal.NotMember)
        if (self.role == RoomMemberRole.OWNER) {
            // Owner self-leave is the handover: the fold honors it only with a
            // valid successor, so refuse every bad shape up front.
            val successor = successorAccountId
                ?: return RoomEventOutcome.Refused(RoomEventRefusal.InvalidSuccessor)
            if (successor == local) {
                return RoomEventOutcome.Refused(RoomEventRefusal.InvalidSuccessor)
            }
            val successorRow = roomRepository.memberRowOf(roomId, successor)
            if (successorRow?.status != RoomMemberStatus.ACTIVE) {
                return RoomEventOutcome.Refused(RoomEventRefusal.InvalidSuccessor)
            }
            return publish { projector.publishMemberRemove(roomId, local, successor) }
        }
        // The successor field is owner-only — a non-owner smuggling one would be
        // ignored whole by the fold; refuse instead.
        if (successorAccountId != null) {
            return RoomEventOutcome.Refused(RoomEventRefusal.InvalidSuccessor)
        }
        return publish { projector.publishMemberRemove(roomId, local) }
    }

    /** Admin-gated pre-check: room known, local ACTIVE, local admin-or-owner. */
    private suspend fun checkAdmin(roomId: RoomId): RoomEventOutcome? {
        val local = localActiveRow(roomId)
            ?: return RoomEventOutcome.Refused(RoomEventRefusal.NotMember)
        if (local.role != RoomMemberRole.ADMIN && local.role != RoomMemberRole.OWNER) {
            return RoomEventOutcome.Refused(RoomEventRefusal.NotAdmin)
        }
        return null
    }

    private suspend fun localActiveRow(roomId: RoomId): RoomMember? {
        val local = localIdentity.getLocalAccountId()
        return roomRepository.memberRowOf(roomId, local)
            ?.takeIf { it.status == RoomMemberStatus.ACTIVE }
    }

    private suspend fun publish(call: suspend () -> Unit): RoomEventOutcome {
        return try {
            call()
            RoomEventOutcome.Published
        } catch (e: DagException.FrontierUnavailable) {
            AppLog.warn(
                component = LogComponent.ORCHESTRATOR,
                event = LogEvent.APPEND_REFUSED,
                message = "Room publish refused — frontier unchainable while syncing",
                fields = mapOf("roomId" to e.roomId),
            )
            RoomEventOutcome.Refused(RoomEventRefusal.NotReady)
        }
    }
}
