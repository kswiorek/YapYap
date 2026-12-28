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
import org.yapyap.orchestrator.dag.DirectRooms
import org.yapyap.orchestrator.dag.RoomCreatedDraft
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.fold.global.GlobalEventProjector
import org.yapyap.orchestrator.fold.room.RoomEventProjector
import org.yapyap.orchestrator.identity.IdentityReader
import org.yapyap.orchestrator.metadata.MetadataSubject
import org.yapyap.orchestrator.metadata.MetadataSubjectKind
import org.yapyap.orchestrator.pipeline.InboundMessagePipeline
import org.yapyap.orchestrator.runtime.CreateResult
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.space.ControlView
import org.yapyap.orchestrator.space.RoomPolicy
import org.yapyap.orchestrator.space.SpaceRoomMetadata
import org.yapyap.orchestrator.space.SpaceViewReader
import org.yapyap.orchestrator.store.MessageRepository
import org.yapyap.orchestrator.store.MetadataReader
import org.yapyap.orchestrator.store.Room
import org.yapyap.orchestrator.store.RoomContentFlags
import org.yapyap.orchestrator.store.RoomMember
import org.yapyap.orchestrator.store.RoomRepository
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId
import org.yapyap.protocol.envelopes.DagPayload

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
    private val directRooms: DirectRooms,
    private val globalEvents: GlobalEventProjector,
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
            // The self room is listed once the global chain confirms this device.
            launch {
                globalEvents.stateChanges.collect {
                    if (_rooms.value.none { it.type == RoomType.SELF }) refreshRooms()
                }
            }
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
                    } else if (change.toState == VerificationState.VERIFIED && !hasBothContentFlags(change.roomId)) {
                        // The node's author and kind are not on the change: refresh while either flag is unset.
                        refreshRooms()
                    }
                }
            }
            // A Text or Call is no room-state change, so the content flags follow the nodes themselves: those
            // ingested and those this device appends (which never pass the pipeline).
            launch { pipeline.ingestResults.collect { refreshForContent(it.payload, it.verificationState) } }
            launch { dagEngine.appended.collect { refreshForContent(it, VerificationState.VERIFIED) } }
        }
    }

    /**
     * Refreshes the list when [payload], a Text or Call, sets a content flag its room does not show yet. The flags
     * only ever go from unset to set, so a room that already shows its flag costs nothing.
     */
    private suspend fun refreshForContent(payload: DagPayload, state: VerificationState) {
        if (state != VerificationState.VERIFIED || (payload !is DagPayload.Text && payload !is DagPayload.Call)) return
        val shown = _rooms.value.firstOrNull { it.roomId == payload.roomId } ?: return
        val own = payload.senderAccountId == localIdentity.getLocalAccountId()
        if (if (own) !shown.ownContent else !shown.othersContent) refreshRooms()
    }

    /** True when the listed [roomId] shows both content flags (or is not listed: its next fold lists it). */
    private fun hasBothContentFlags(roomId: RoomId): Boolean =
        _rooms.value.firstOrNull { it.roomId == roomId }?.let { it.ownContent && it.othersContent } ?: true

    fun stop() {
        collectJob?.cancel()
        collectJob = null
    }

    /**
     * Every room the local account sees: the standalone rooms, and the rooms of spaces it is `ACTIVE` in. A control
     * room is never listed, nor a room that claims a space without a valid link (the link rule, [RoomPolicy]); a
     * room claiming a space whose control room is not committed here yet is a space room still arriving. Each
     * space's control view and room metadata are loaded once for the whole pass.
     */
    private suspend fun refreshRooms() {
        val local = localIdentity.getLocalAccountId()
        val controls = roomRepository.controlRoomIds().mapNotNull { spaceViews.control(SpaceId(it)) }
            .associateBy { it.spaceId }
        val roomFields = controls.keys.associateWith {
            SpaceRoomMetadata.fieldsBySubject(metadata.entriesOfKind(MetadataSubjectKind.ROOM, it.roomId))
        }
        val records = roomRepository.allChatRooms()
        val memberRows = roomRepository.memberStatusesOfRooms(records.map { it.roomId })
        val flags = messageRepository.contentFlags(local)
        val stored = records.mapNotNull { record ->
            val control = record.spaceId?.let { controls[it] }
            val members = memberRows[record.roomId].orEmpty()
            val policy = spaceViews.policyOf(record, control, members)
            val listed = policy.isStandalone ||
                    (policy.isLinked && members.any { it.accountId == local && it.status == RoomMemberStatus.ACTIVE })
            if (listed) {
                val fields = control?.takeIf { policy.isLinked }
                    ?.let { roomFields[it.spaceId]?.get(MetadataSubject.Room(record.roomId)) }.orEmpty()
                detailsOf(record, policy, control, local, members, fields, flags[record.roomId] ?: RoomContentFlags.NONE)
                    ?.takeIf { it.type != RoomType.UNKNOWN }
            } else {
                null
            }
        }
        val listsSelf = stored.any { it.type == RoomType.SELF } ||
                identityReader.isDeviceProvisional(localIdentity.getLocalDeviceId())
        _rooms.value = if (listsSelf) stored else stored + unwrittenSelfRoom(local)
    }

    override suspend fun room(roomId: RoomId): RoomDetails? {
        val local = localIdentity.getLocalAccountId()
        val record = roomRepository.roomOf(roomId) ?: return unwrittenRoom(roomId, local)
        val control = record.spaceId?.let { spaceViews.control(it) }
        val members = roomRepository.memberStatusesOfRoom(roomId)
        val policy = spaceViews.policyOf(record, control, members)
        val fields = control?.takeIf { policy.isLinked }?.let {
            SpaceRoomMetadata.textFields(metadata.entriesOf(MetadataSubject.Room(roomId), it.spaceId.roomId))
        }.orEmpty()
        val flags = messageRepository.contentFlags(local, roomId)[roomId] ?: RoomContentFlags.NONE
        return detailsOf(record, policy, control, local, members, fields, flags)
    }

    /**
     * The local account's DM or self room [roomId] before anything of it is stored here (docs/modules/friends/friends.md
     * §6.2): its members `ACTIVE` with every bit, as its genesis will seat them. Null for any other unknown room.
     */
    private suspend fun unwrittenRoom(roomId: RoomId, local: AccountId): RoomDetails? {
        if (roomId == directRooms.selfRoom()) return unwrittenSelfRoom(local)
        val pair = directRooms.pairOf(roomId)?.takeIf { local in it } ?: return null
        return unwritten(roomId, RoomType.DIRECT, listOf(pair.first, pair.second), directAccount = pair.other(local))
    }

    private suspend fun unwrittenSelfRoom(local: AccountId): RoomDetails =
        unwritten(directRooms.selfRoom(), RoomType.SELF, listOf(local), directAccount = null)

    private fun unwritten(
        roomId: RoomId,
        type: RoomType,
        members: List<AccountId>,
        directAccount: AccountId?,
    ): RoomDetails = RoomDetails(
        roomId = roomId,
        name = "",
        type = type,
        spaceId = null,
        archived = false,
        members = members.map { RoomMemberView(it, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE) },
        accessBits = AccessBit.GRANTABLE,
        hasNewerContent = false,
        directAccount = directAccount,
        ownContent = false,
        othersContent = false,
        ownStart = false,
    )

    override suspend fun directRoom(account: AccountId): RoomId? = directRooms.roomWith(account)

    private suspend fun detailsOf(
        record: Room,
        policy: RoomPolicy,
        control: ControlView?,
        local: AccountId,
        /** The room's committed member rows, read by the caller. */
        memberRows: List<RoomMember>,
        /** The control room's text metadata of this room; empty unless the room is linked. */
        fields: Map<String, String>,
        flags: RoomContentFlags,
    ): RoomDetails? {
        if (policy.isControlRoom) return null
        val roomId = record.roomId
        val own = memberRows.firstOrNull { it.accountId == local }
        // Another account's self room, which it can send here, is none of the user's rooms.
        if (record.type == RoomType.SELF && own == null) return null
        val space = control?.takeIf { policy.isLinked }
        val direct = record.type == RoomType.DIRECT
        return RoomDetails(
            roomId = roomId,
            name = SpaceRoomMetadata.nameOf(fields, record),
            type = record.type,
            spaceId = space?.spaceId,
            archived = record.settings.archived || space?.settings?.archived == true,
            members = memberRows.map { RoomMemberView(it.accountId, it.role, it.status) },
            accessBits = own?.accessBits.orEmpty(),
            hasNewerContent = flags.hasUnsupported,
            directAccount = if (direct) memberRows.firstOrNull { it.accountId != local }?.accountId else null,
            ownContent = flags.ownContent,
            othersContent = flags.othersContent,
            // Their genesis is minted by whichever write comes first, so it says nothing about intent (§5.1).
            ownStart = !direct && record.type != RoomType.SELF && flags.ownStart,
        )
    }

    override suspend fun createRoom(name: String?, members: Set<AccountId>): CreateResult<RoomId, CreateRoomRefusal> {
        if (members.isEmpty()) return CreateResult.Refused(CreateRoomRefusal.EMPTY_MEMBERS)
        val local = localIdentity.getLocalAccountId()
        val full = members + local
        for (member in full) {
            if (identityReader.getAccountIdentity(member) == null) {
                return CreateResult.Refused(CreateRoomRefusal.UNKNOWN_MEMBER)
            }
        }
        val roomName = name?.trim().orEmpty()
        val roomId = try {
            projector.publishRoomCreated(RoomCreatedDraft(full, roomName, RoomType.TEXT_CHANNEL))
        } catch (_: DagException.LocalDeviceUnconfirmed) {
            return CreateResult.Refused(CreateRoomRefusal.NOT_READY)
        }
        refreshRooms()
        return CreateResult.Created(roomId)
    }

    override suspend fun addMember(roomId: RoomId, target: AccountId): Outcome<RoomEventRefusal> {
        refuseUnknownOrSpaceRoom(roomId)?.let { return it }
        checkAdmin(roomId)?.let { return it }
        if (identityReader.getAccountIdentity(target) == null) {
            return Outcome.Refused(RoomEventRefusal.UnknownMember)
        }
        return publish { projector.publishMemberAdd(roomId, target) }
    }

    /**
     * Why [roomId] cannot have its membership changed here: unknown, a DM or the self room (their members are fixed),
     * or a room of a space (the space's to change).
     */
    private suspend fun refuseUnknownOrSpaceRoom(roomId: RoomId): Outcome<RoomEventRefusal>? {
        if (roomId == directRooms.selfRoom()) return Outcome.Refused(RoomEventRefusal.SelfRoom)
        val record = roomRepository.roomOf(roomId)
            ?: return Outcome.Refused(
                if (directRooms.pairOf(roomId) != null) RoomEventRefusal.DirectRoom else RoomEventRefusal.RoomNotFound,
            )
        return when {
            record.type == RoomType.DIRECT -> Outcome.Refused(RoomEventRefusal.DirectRoom)
            spaceViews.policyOf(record).isSpaceRoom -> Outcome.Refused(RoomEventRefusal.SpaceRoom)
            else -> null
        }
    }

    private suspend fun verifyAccount(roomId: RoomId, target: AccountId): Outcome<RoomEventRefusal>? {
        val targetRow = roomRepository.memberRowOf(roomId, target)
        if (targetRow?.status != RoomMemberStatus.ACTIVE) {
            return Outcome.Refused(RoomEventRefusal.NotMember)
        }
        if (targetRow.role == RoomMemberRole.OWNER) {
            return Outcome.Refused(RoomEventRefusal.OwnerIrrevocable)
        }
        return null
    }

    /** The first refusal of changing [target]'s standing in [roomId]: the room, the local admin right, the target. */
    private suspend fun refuseMemberChange(roomId: RoomId, target: AccountId): Outcome<RoomEventRefusal>? =
        refuseUnknownOrSpaceRoom(roomId) ?: checkAdmin(roomId) ?: verifyAccount(roomId, target)

    override suspend fun removeMember(roomId: RoomId, target: AccountId): Outcome<RoomEventRefusal> {
        refuseMemberChange(roomId, target)?.let { return it }
        return publish { projector.publishMemberRemove(roomId, target) }
    }

    override suspend fun grantAdmin(roomId: RoomId, target: AccountId): Outcome<RoomEventRefusal> {
        refuseMemberChange(roomId, target)?.let { return it }
        return publish { projector.publishAddAdmin(roomId, target) }
    }

    override suspend fun revokeAdmin(roomId: RoomId, target: AccountId): Outcome<RoomEventRefusal> {
        refuseMemberChange(roomId, target)?.let { return it }
        return publish { projector.publishRemoveAdmin(roomId, target) }
    }

    override suspend fun leaveRoom(roomId: RoomId, successorAccountId: AccountId?): Outcome<RoomEventRefusal> {
        refuseUnknownOrSpaceRoom(roomId)?.let { return it }
        val local = localIdentity.getLocalAccountId()
        val self = roomRepository.memberRowOf(roomId, local)
            ?.takeIf { it.status == RoomMemberStatus.ACTIVE }
            ?: return Outcome.Refused(RoomEventRefusal.NotMember)
        if (self.role == RoomMemberRole.OWNER) {
            // Owner self-leave is the handover: the fold honors it only with a
            // valid successor, so refuse every bad shape up front.
            val successor = successorAccountId
                ?: return Outcome.Refused(RoomEventRefusal.InvalidSuccessor)
            if (successor == local) {
                return Outcome.Refused(RoomEventRefusal.InvalidSuccessor)
            }
            val successorRow = roomRepository.memberRowOf(roomId, successor)
            if (successorRow?.status != RoomMemberStatus.ACTIVE) {
                return Outcome.Refused(RoomEventRefusal.InvalidSuccessor)
            }
            return publish { projector.publishMemberRemove(roomId, local, successor) }
        }
        // The successor field is owner-only — a non-owner smuggling one would be
        // ignored whole by the fold; refuse instead.
        if (successorAccountId != null) {
            return Outcome.Refused(RoomEventRefusal.InvalidSuccessor)
        }
        return publish { projector.publishMemberRemove(roomId, local) }
    }

    /** Admin-gated pre-check: room known, local ACTIVE, local admin-or-owner. */
    private suspend fun checkAdmin(roomId: RoomId): Outcome<RoomEventRefusal>? {
        val local = localActiveRow(roomId)
            ?: return Outcome.Refused(RoomEventRefusal.NotMember)
        if (local.role != RoomMemberRole.ADMIN && local.role != RoomMemberRole.OWNER) {
            return Outcome.Refused(RoomEventRefusal.NotAdmin)
        }
        return null
    }

    private suspend fun localActiveRow(roomId: RoomId): RoomMember? {
        val local = localIdentity.getLocalAccountId()
        return roomRepository.memberRowOf(roomId, local)
            ?.takeIf { it.status == RoomMemberStatus.ACTIVE }
    }

    private suspend fun publish(call: suspend () -> Unit): Outcome<RoomEventRefusal> {
        return try {
            call()
            Outcome.Published
        } catch (e: DagException) {
            AppLog.warn(
                component = LogComponent.ORCHESTRATOR,
                event = LogEvent.APPEND_REFUSED,
                message = "Room publish refused while syncing",
                fields = mapOf("reason" to e.message),
            )
            Outcome.Refused(RoomEventRefusal.NotReady)
        }
    }
}
