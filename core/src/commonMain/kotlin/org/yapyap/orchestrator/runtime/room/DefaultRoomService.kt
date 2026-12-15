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
import org.yapyap.orchestrator.space.ControlView
import org.yapyap.orchestrator.space.RoomPolicy
import org.yapyap.orchestrator.space.SpaceRoomMetadata
import org.yapyap.orchestrator.space.SpaceViewReader
import org.yapyap.orchestrator.store.MessageRepository
import org.yapyap.orchestrator.store.MetadataReader
import org.yapyap.orchestrator.store.Room
import org.yapyap.orchestrator.store.RoomMember
import org.yapyap.orchestrator.store.RoomRepository
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId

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
    private val metadata: MetadataReader,
) : RoomService {

    private val _rooms = MutableStateFlow<List<RoomDetails>>(emptyList())
    override val rooms: StateFlow<List<RoomDetails>> = _rooms.asStateFlow()

    private var collectJob: Job? = null

    fun start(scope: CoroutineScope) {
        if (collectJob?.isActive == true) return
        collectJob = scope.launch {
            refreshRooms()
            // Control-room commits (SpaceChanged: name, archive, link, membership) arrive here as well as room commits.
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
     * Every room the local account sees: the standalone rooms, and the rooms of spaces it is `ACTIVE` in. A control
     * room is never listed, nor a room that claims a space without a valid link (the link rule, [RoomPolicy]); a
     * room claiming a space whose control room is not committed here yet is a space room still arriving. Each
     * space's control view is loaded once for the whole pass.
     */
    private suspend fun refreshRooms() {
        val local = localIdentity.getLocalAccountId()
        val controls = roomRepository.controlRoomIds().mapNotNull { spaceViews.control(SpaceId(it)) }
            .associateBy { it.spaceId }
        _rooms.value = roomRepository.allChatRoomIds().mapNotNull { roomId ->
            val record = roomRepository.roomOf(roomId) ?: return@mapNotNull null
            val control = record.spaceId?.let { controls[it] }
            val policy = spaceViews.policyOf(record, control)
            val listed = policy.isStandalone ||
                    (policy.isLinked && roomRepository.memberRowOf(roomId, local)?.status == RoomMemberStatus.ACTIVE)
            if (listed) detailsOf(record, policy, control, local)?.takeIf { it.type != RoomType.UNKNOWN } else null
        }
    }

    override suspend fun room(roomId: RoomId): RoomDetails? {
        val record = roomRepository.roomOf(roomId) ?: return null
        val control = record.spaceId?.let { spaceViews.control(it) }
        return detailsOf(record, spaceViews.policyOf(record, control), control, localIdentity.getLocalAccountId())
    }

    private suspend fun detailsOf(
        record: Room,
        policy: RoomPolicy,
        control: ControlView?,
        local: AccountId,
    ): RoomDetails? {
        if (policy.isControlRoom) return null
        val roomId = record.roomId
        val members = roomRepository.memberStatusesOfRoom(roomId)
            .map { RoomMemberView(it.accountId, it.role, it.status) }
        val own = roomRepository.memberRowOf(roomId, local)
        val space = control?.takeIf { policy.isLinked }
        return RoomDetails(
            roomId = roomId,
            name = space?.let { SpaceRoomMetadata.nameOf(SpaceRoomMetadata.of(metadata, it.spaceId, record), record) }
                ?: record.name,
            type = record.type,
            spaceId = space?.spaceId,
            archived = record.settings.archived || space?.settings?.archived == true,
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
        refuseUnknownOrSpaceRoom(roomId)?.let { return it }
        checkAdmin(roomId)?.let { return it }
        if (identityReader.getAccountIdentity(target) == null) {
            return RoomEventOutcome.Refused(RoomEventRefusal.UnknownMember)
        }
        return publish { projector.publishMemberAdd(roomId, target) }
    }

    /** Why [roomId] cannot have its membership changed here: unknown, or a room of a space (the space's to change). */
    private suspend fun refuseUnknownOrSpaceRoom(roomId: RoomId): RoomEventOutcome? {
        val record = roomRepository.roomOf(roomId)
            ?: return RoomEventOutcome.Refused(RoomEventRefusal.RoomNotFound)
        if (!spaceViews.policyOf(record).isSpaceRoom) return null
        return RoomEventOutcome.Refused(RoomEventRefusal.SpaceRoom)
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
        refuseUnknownOrSpaceRoom(roomId)?.let { return it }
        checkAdmin(roomId)?.let { return it }
        verifyAccount(roomId, target)?.let { return it }
        return publish { projector.publishMemberRemove(roomId, target) }
    }

    override suspend fun grantAdmin(roomId: RoomId, target: AccountId): RoomEventOutcome {
        refuseUnknownOrSpaceRoom(roomId)?.let { return it }
        checkAdmin(roomId)?.let { return it }
        verifyAccount(roomId, target)?.let { return it }
        return publish { projector.publishAddAdmin(roomId, target) }
    }

    override suspend fun revokeAdmin(roomId: RoomId, target: AccountId): RoomEventOutcome {
        refuseUnknownOrSpaceRoom(roomId)?.let { return it }
        checkAdmin(roomId)?.let { return it }
        verifyAccount(roomId, target)?.let { return it }
        return publish { projector.publishRemoveAdmin(roomId, target) }
    }

    override suspend fun leaveRoom(roomId: RoomId, successorAccountId: AccountId?): RoomEventOutcome {
        val record = roomRepository.roomOf(roomId)
            ?: return RoomEventOutcome.Refused(RoomEventRefusal.RoomNotFound)
        if (spaceViews.policyOf(record).isSpaceRoom) return RoomEventOutcome.Refused(RoomEventRefusal.SpaceRoom)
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
