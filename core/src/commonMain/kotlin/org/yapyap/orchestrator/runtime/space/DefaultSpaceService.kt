package org.yapyap.orchestrator.runtime.space

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import org.yapyap.crypto.identity.LocalIdentity
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.logging.guarded
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.dag.DagException
import org.yapyap.orchestrator.dag.RoomCreatedDraft
import org.yapyap.orchestrator.fold.room.RoomEventProjector
import org.yapyap.orchestrator.identity.IdentityReader
import org.yapyap.orchestrator.metadata.MetadataSubject
import org.yapyap.orchestrator.metadata.admitWithinBudget
import org.yapyap.orchestrator.space.ControlView
import org.yapyap.orchestrator.space.RoomSettingEntries
import org.yapyap.orchestrator.space.RoomView
import org.yapyap.orchestrator.space.SpaceOfferInbox
import org.yapyap.orchestrator.space.SpaceReconciler
import org.yapyap.orchestrator.space.SpaceViewReader
import org.yapyap.orchestrator.space.hasOutstandingJoin
import org.yapyap.orchestrator.store.MessageRepository
import org.yapyap.orchestrator.store.MetadataReader
import org.yapyap.orchestrator.store.RoomMember
import org.yapyap.orchestrator.store.RoomRepository
import org.yapyap.orchestrator.store.SpaceRepository
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.JoinPolicy
import org.yapyap.protocol.MAX_ROOM_CREATED_MEMBERS
import org.yapyap.protocol.MAX_WIRE_ID_LIST
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoleId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId
import org.yapyap.protocol.envelopes.MetadataBounds
import org.yapyap.protocol.envelopes.MetadataEntry
import org.yapyap.protocol.envelopes.SpaceOfferPayload
import org.yapyap.protocol.envelopes.hasEntryShapeProblems
import org.yapyap.routing.router.MessageCarrier
import kotlin.uuid.Uuid

/**
 * Space management over the room projector's publish path. Every action checks the local projection, writes the
 * control room, and then runs a [SpaceReconciler] pass, which writes the room events the control change implies
 * citing the control node as their `cause` (R5). Room creation is the one inverse order, because the room id
 * comes from its genesis: genesis, access entry and link are written here, the rest is the reconciler's.
 */
internal class DefaultSpaceService(
    private val projector: RoomEventProjector,
    private val views: SpaceViewReader,
    private val roomRepository: RoomRepository,
    private val messageRepository: MessageRepository,
    private val spaceRepository: SpaceRepository,
    private val metadata: MetadataReader,
    private val offerInbox: SpaceOfferInbox,
    private val messageCarrier: MessageCarrier,
    private val identityReader: IdentityReader,
    private val localIdentity: LocalIdentity,
    private val orchestratorConfig: StateFlow<OrchestratorConfig>,
    private val spaceReconciler: SpaceReconciler,
) : SpaceService {

    private val spacesFlow = MutableStateFlow<List<SpaceDetails>>(emptyList())
    override val spaces: StateFlow<List<SpaceDetails>> = spacesFlow.asStateFlow()

    private val offersFlow = MutableStateFlow<List<SpaceOfferView>>(emptyList())
    override val offers: StateFlow<List<SpaceOfferView>> = offersFlow.asStateFlow()

    /** Wakes the one refresh worker; requests made while it runs collapse into a single further pass. */
    private val refreshTrigger = Channel<Unit>(Channel.CONFLATED)

    private var collectJob: Job? = null

    fun start(scope: CoroutineScope) {
        if (collectJob?.isActive == true) return
        collectJob = scope.launch {
            launch {
                refreshTrigger.receiveAsFlow().collect {
                    guarded(
                        component = LogComponent.ORCHESTRATOR,
                        event = LogEvent.SPACE_RECONCILED,
                        message = "Space list refresh failed",
                    ) { refreshSpaces() }
                }
            }
            requestRefresh()
            launch { projector.stateChanges.collect { requestRefresh() } }
            launch { offerInbox.offers.collect { requestRefresh() } }
        }
    }

    fun stop() {
        collectJob?.cancel()
        collectJob = null
    }

    // ------------------------------------------------------------------
    // Reads
    // ------------------------------------------------------------------

    private fun requestRefresh() {
        refreshTrigger.trySend(Unit)
    }

    private suspend fun refreshSpaces() {
        val local = localIdentity.getLocalAccountId()
        spacesFlow.value = roomRepository.controlRoomIds().mapNotNull { id -> detailsOf(SpaceId(id), local) }
        offersFlow.value = offerInbox.offers.value.map {
            SpaceOfferView(it.spaceId, it.inviter, it.nameHint, it.receivedAt, joining = hasJoined(it.spaceId, local))
        }
    }

    /** The local account is in the space, or its join of the control room is outstanding. */
    private suspend fun hasJoined(spaceId: SpaceId, local: AccountId): Boolean =
        roomRepository.memberRowOf(spaceId.roomId, local)?.status == RoomMemberStatus.ACTIVE ||
                hasOutstandingJoin(roomRepository, messageRepository, spaceId.roomId, local)

    private suspend fun detailsOf(spaceId: SpaceId, local: AccountId): SpaceDetails? {
        val control = views.control(spaceId) ?: return null
        val row = control.members[local]?.takeIf { it.status == RoomMemberStatus.ACTIVE } ?: return null
        val linked = views.linkedRooms(control)
        val rooms = linked.mapNotNull { view ->
            val own = view.members[local]?.takeIf { it.status == RoomMemberStatus.ACTIVE } ?: return@mapNotNull null
            val roomMetadata = metadata.entriesOf(MetadataSubject.Room(view.roomId)).textFields()
            SpaceRoomView(
                roomId = view.roomId,
                name = roomMetadata[MetadataBounds.NAME_KEY] ?: view.room.name,
                type = view.room.type,
                accessBits = own.accessBits,
                defaultRoleBits = control.catalog.access[view.roomId to control.defaultRoleId].orEmpty(),
                archived = view.room.settings.archived,
                metadata = roomMetadata,
            )
        }
        return SpaceDetails(
            spaceId = spaceId,
            name = nameOf(control),
            archived = control.settings.archived,
            joinPolicy = control.settings.joinPolicy,
            localRole = row.role,
            defaultRoleId = control.defaultRoleId,
            roles = (listOf(control.defaultRoleId) + control.catalog.roles).map { roleViewOf(control, it, linked) },
            metadata = metadata.entriesOf(MetadataSubject.Space(spaceId)).textFields(),
            members = control.members.values.map {
                SpaceMemberView(it.accountId, it.role, it.status, control.catalog.assignments[it.accountId].orEmpty())
            },
            rooms = rooms,
        )
    }

    private suspend fun roleViewOf(control: ControlView, roleId: RoleId, linked: List<RoomView>): SpaceRoleView =
        SpaceRoleView(
            roleId = roleId,
            metadata = metadata.entriesOf(MetadataSubject.Role(roleId)).textFields(),
            roomBits = linked.associate { it.roomId to control.catalog.access[it.roomId to roleId].orEmpty() },
        )

    private suspend fun nameOf(control: ControlView): String =
        metadata.entriesOf(MetadataSubject.Space(control.spaceId)).textFields()[MetadataBounds.NAME_KEY]
            ?: roomRepository.roomOf(control.spaceId.roomId)?.name.orEmpty()

    private fun List<MetadataEntry>.textFields(): Map<String, String> =
        mapNotNull { entry -> entry.value?.let { entry.key to it } }.toMap()

    // ------------------------------------------------------------------
    // Creation
    // ------------------------------------------------------------------

    override suspend fun createSpace(name: String, invites: Set<AccountId>): CreateSpaceResult {
        val trimmed = name.trim()
        if (nameProblem(trimmed)) return CreateSpaceResult.Refused(SpaceEventRefusal.InvalidName)
        val local = localIdentity.getLocalAccountId()
        val targets = invites - local
        if (targets.any { identityReader.getAccountIdentity(it) == null }) {
            return CreateSpaceResult.Refused(SpaceEventRefusal.UnknownAccount)
        }
        val spaceId = projector.publishSpaceCreated(trimmed)
        for (target in targets) {
            val outcome = invite(spaceId, target)
            if (outcome is SpaceEventOutcome.Refused) {
                AppLog.warn(
                    component = LogComponent.ORCHESTRATOR,
                    event = LogEvent.APPEND_REFUSED,
                    message = "Invite of a new space's first member refused",
                    fields = mapOf("spaceId" to spaceId.roomId, "target" to target, "reason" to outcome.reason),
                )
            }
        }
        return CreateSpaceResult.Created(spaceId)
    }

    override suspend fun createRoom(
        spaceId: SpaceId,
        name: String,
        type: RoomType,
        defaultRoleBits: Set<AccessBit>,
    ): CreateSpaceRoomResult {
        val trimmed = name.trim()
        if (nameProblem(trimmed)) return CreateSpaceRoomResult.Refused(SpaceEventRefusal.InvalidName)
        if (type != RoomType.TEXT_CHANNEL && type != RoomType.VOICE_CHANNEL) {
            return CreateSpaceRoomResult.Refused(SpaceEventRefusal.InvalidRoomType)
        }
        val open = when (val gate = authorize(spaceId, Authority.ADMIN)) {
            is Gate.Closed -> return CreateSpaceRoomResult.Refused(gate.reason)
            is Gate.Open -> gate
        }
        return try {
            CreateSpaceRoomResult.Created(createLinkedRoom(open, trimmed, type, defaultRoleBits))
        } catch (_: DagException.FrontierUnavailable) {
            CreateSpaceRoomResult.Refused(historyIncomplete(spaceId))
        }
    }

    /**
     * The room's genesis (members: the owner and the author first, then the admins, and every member when the
     * default role reads it; owner: the space owner; bans: the space's), the members and bans beyond the genesis
     * bounds, the access map entry, the link, and then a reconcile pass for the room's admins and invites. The
     * access entry goes in before the link: a linked room without one would read as closed to everybody.
     */
    private suspend fun createLinkedRoom(open: Gate.Open, name: String, type: RoomType, bits: Set<AccessBit>): RoomId {
        val control = open.control
        val local = open.local
        val owner = control.owner ?: local
        val everyoneReads = AccessBit.READ in bits
        val active = control.members.values.filter { it.status == RoomMemberStatus.ACTIVE }
        val genesisMembers = (listOf(owner, local) +
                active.filter { everyoneReads || it.role != RoomMemberRole.MEMBER }.map { it.accountId }).distinct()
        val bans = control.members.values.filter { it.status == RoomMemberStatus.BANNED }.map { it.accountId }
        val settings = buildList {
            add(RoomSettingEntries.defaultBits(bits))
            add(
                RoomSettingEntries.joinPolicy(
                    if (control.settings.joinPolicy == JoinPolicy.OPEN && everyoneReads) JoinPolicy.OPEN else JoinPolicy.CLOSED,
                ),
            )
            if (control.settings.archived) add(RoomSettingEntries.archived(true))
        }
        val roomId = projector.publishRoomCreated(
            RoomCreatedDraft(
                memberAccountIds = genesisMembers.take(MAX_ROOM_CREATED_MEMBERS).toSet(),
                roomName = name,
                roomType = type,
                spaceId = control.spaceId,
                owner = owner,
                settings = settings,
                bans = bans.take(MAX_WIRE_ID_LIST),
            ),
        )
        for (member in genesisMembers.drop(MAX_ROOM_CREATED_MEMBERS)) projector.publishMemberAdd(roomId, member)
        projector.publishSpaceRoomAccess(control.spaceId, roomId, control.defaultRoleId, bits)
        val link = projector.publishSpaceRoomLink(control.spaceId, roomId, type)
        for (target in bans.drop(MAX_WIRE_ID_LIST)) projector.publishMemberBan(roomId, target, link)
        reconcile(control.spaceId)
        requestRefresh()
        return roomId
    }

    // ------------------------------------------------------------------
    // Policy: access, settings, metadata
    // ------------------------------------------------------------------

    override suspend fun setRoleAccess(
        spaceId: SpaceId,
        roomId: RoomId,
        roleId: RoleId,
        bits: Set<AccessBit>,
    ): SpaceEventOutcome = actWriting(spaceId, Authority.ADMIN) { gate ->
        if (roomId !in gate.control.catalog.links) return@actWriting SpaceEventRefusal.RoomNotFound
        if (!roleExists(gate.control, roleId)) return@actWriting SpaceEventRefusal.RoleNotFound
        projector.publishSpaceRoomAccess(spaceId, roomId, roleId, bits)
        null
    }

    override suspend fun setRoomArchived(spaceId: SpaceId, roomId: RoomId, archived: Boolean): SpaceEventOutcome =
        actWriting(spaceId, Authority.ADMIN) { gate ->
            if (roomId !in gate.control.catalog.links) return@actWriting SpaceEventRefusal.RoomNotFound
            projector.publishSpaceRoomSetting(spaceId, roomId, RoomSettingEntries.archived(archived))
            null
        }

    override suspend fun setJoinPolicy(spaceId: SpaceId, policy: JoinPolicy): SpaceEventOutcome =
        actWriting(spaceId, Authority.ADMIN) {
            projector.publishSetting(spaceId.roomId, RoomSettingEntries.joinPolicy(policy))
            null
        }

    override suspend fun archiveSpace(spaceId: SpaceId): SpaceEventOutcome = setSpaceArchived(spaceId, true)

    override suspend fun unarchiveSpace(spaceId: SpaceId): SpaceEventOutcome = setSpaceArchived(spaceId, false)

    private suspend fun setSpaceArchived(spaceId: SpaceId, archived: Boolean): SpaceEventOutcome =
        actWriting(spaceId, Authority.OWNER) {
            projector.publishSetting(spaceId.roomId, RoomSettingEntries.archived(archived))
            null
        }

    override suspend fun setSpaceMetadata(spaceId: SpaceId, fields: Map<String, String?>): SpaceEventOutcome =
        act(spaceId, Authority.ADMIN) {
            val entries = fields.map { (key, value) -> MetadataEntry(key, value) }
            metadataRefusal(entries)?.let { return@act it }
            projector.publishSpaceMetadata(spaceId, entries, emptyList())
            null
        }

    override suspend fun setRoomMetadata(
        spaceId: SpaceId,
        roomId: RoomId,
        fields: Map<String, String?>,
    ): SpaceEventOutcome = act(spaceId, Authority.ADMIN) { gate ->
        if (roomId !in gate.control.catalog.links) return@act SpaceEventRefusal.RoomNotFound
        val entries = fields.map { (key, value) -> MetadataEntry(key, value) }
        metadataRefusal(entries)?.let { return@act it }
        projector.publishSpaceRoomMetadata(spaceId, roomId, entries, emptyList())
        null
    }

    // ------------------------------------------------------------------
    // Custom roles
    // ------------------------------------------------------------------

    override suspend fun createRole(spaceId: SpaceId, fields: Map<String, String>): CreateRoleResult {
        var created: RoleId? = null
        val outcome = act(spaceId, Authority.ADMIN) {
            val entries = fields.map { (key, value) -> MetadataEntry(key, value) }
            metadataRefusal(entries)?.let { return@act it }
            val roleId = RoleId(Uuid.random())
            projector.publishRoleCreated(spaceId, roleId, entries)
            created = roleId
            null
        }
        return when (outcome) {
            is SpaceEventOutcome.Refused -> CreateRoleResult.Refused(outcome.reason)
            SpaceEventOutcome.Published -> CreateRoleResult.Created(checkNotNull(created))
        }
    }

    override suspend fun setRoleMetadata(
        spaceId: SpaceId,
        roleId: RoleId,
        fields: Map<String, String?>,
    ): SpaceEventOutcome = act(spaceId, Authority.ADMIN) { gate ->
        if (!roleExists(gate.control, roleId)) return@act SpaceEventRefusal.RoleNotFound
        val entries = fields.map { (key, value) -> MetadataEntry(key, value) }
        metadataRefusal(entries)?.let { return@act it }
        projector.publishRoleMetadata(spaceId, roleId, entries)
        null
    }

    override suspend fun assignRole(spaceId: SpaceId, target: AccountId, roleId: RoleId): SpaceEventOutcome =
        actWriting(spaceId, Authority.ADMIN) { gate ->
            if (roleId !in gate.control.catalog.roles) return@actWriting SpaceEventRefusal.RoleNotFound
            if (gate.control.members[target]?.status != RoomMemberStatus.ACTIVE ||
                roleId in gate.control.catalog.assignments[target].orEmpty()
            ) {
                return@actWriting SpaceEventRefusal.TargetNotEligible
            }
            projector.publishRoleAssign(spaceId, target, roleId)
            null
        }

    override suspend fun unassignRole(spaceId: SpaceId, target: AccountId, roleId: RoleId): SpaceEventOutcome =
        actWriting(spaceId, Authority.ADMIN) { gate ->
            if (roleId !in gate.control.catalog.roles) return@actWriting SpaceEventRefusal.RoleNotFound
            if (roleId !in gate.control.catalog.assignments[target].orEmpty()) {
                return@actWriting SpaceEventRefusal.TargetNotEligible
            }
            projector.publishRoleUnassign(spaceId, target, roleId)
            null
        }

    override suspend fun deleteRole(spaceId: SpaceId, roleId: RoleId): SpaceEventOutcome =
        actWriting(spaceId, Authority.ADMIN) { gate ->
            if (roleId !in gate.control.catalog.roles) return@actWriting SpaceEventRefusal.RoleNotFound
            projector.publishRoleDeleted(spaceId, roleId)
            null
        }

    /** The default role, or a live custom role. */
    private fun roleExists(control: ControlView, roleId: RoleId): Boolean =
        roleId == control.defaultRoleId || roleId in control.catalog.roles

    /** Mirrors what the fold would otherwise drop silently: shapes, the name, and the network's text budget. */
    private fun metadataRefusal(entries: List<MetadataEntry>): SpaceEventRefusal? {
        entries.firstOrNull { it.key == MetadataBounds.NAME_KEY && it.value != null }?.let { name ->
            if (listOf(name).hasEntryShapeProblems(allowNullValues = false)) return SpaceEventRefusal.InvalidName
        }
        if (entries.hasEntryShapeProblems(allowNullValues = true)) return SpaceEventRefusal.InvalidMetadata
        val fields = entries.filter { it.key != MetadataBounds.NAME_KEY && it.value != null }
        val admitted = admitWithinBudget(fields, orchestratorConfig.value.metadataBudgetBytes)
        return SpaceEventRefusal.InvalidMetadata.takeIf { admitted.size < fields.size }
    }

    private fun nameProblem(name: String): Boolean =
        listOf(MetadataEntry(MetadataBounds.NAME_KEY, name)).hasEntryShapeProblems(allowNullValues = false)

    // ------------------------------------------------------------------
    // Invitations and offers
    // ------------------------------------------------------------------

    override suspend fun invite(spaceId: SpaceId, target: AccountId): SpaceEventOutcome =
        act(spaceId, Authority.ADMIN) { gate ->
            if (identityReader.getAccountIdentity(target) == null) return@act SpaceEventRefusal.UnknownAccount
            val status = gate.control.members[target]?.status
            if (target == gate.local || status == RoomMemberStatus.ACTIVE || status == RoomMemberStatus.BANNED) {
                return@act SpaceEventRefusal.TargetNotEligible
            }
            projector.publishMemberInvite(spaceId.roomId, target)
            // The offer's room parents must include the room invites the pass writes.
            reconcile(spaceId)
            sendOffer(gate.control, gate.local, target)
            null
        }

    override suspend fun shareOffer(spaceId: SpaceId, target: AccountId): SpaceEventOutcome =
        act(spaceId, Authority.MEMBER) { gate ->
            if (gate.control.settings.joinPolicy != JoinPolicy.OPEN) return@act SpaceEventRefusal.SpaceClosed
            if (identityReader.getAccountIdentity(target) == null) return@act SpaceEventRefusal.UnknownAccount
            if (gate.control.members[target]?.status in HELD_STATUSES) return@act SpaceEventRefusal.TargetNotEligible
            sendOffer(views.control(spaceId) ?: gate.control, gate.local, target)
            null
        }

    /**
     * Sends [target] the offer for the space as it stands: the control frontier (the invite included, when one
     * was just written), the frontier of every room the default role reads, and the inviter and the `ACTIVE`
     * admins as the accounts to ask for the history.
     */
    private suspend fun sendOffer(control: ControlView, local: AccountId, target: AccountId) {
        val roomParents = views.linkedRooms(control)
            .filter { defaultRoleReads(control, it) }
            .mapNotNull { view ->
                frontierOf(view.roomId).takeIf { it.isNotEmpty() }
                    ?.let { SpaceOfferPayload.RoomParents(view.roomId, it) }
            }
            .take(MAX_WIRE_ID_LIST)
        val admins = control.members.values
            .filter { it.status == RoomMemberStatus.ACTIVE && it.role != RoomMemberRole.MEMBER }
            .map { it.accountId }
        val hint = nameOf(control).takeIf { it.encodeToByteArray().size <= MetadataBounds.MAX_NAME_BYTES }
        messageCarrier.sendSpaceOffer(
            target,
            SpaceOfferPayload.Offer(
                spaceId = control.spaceId,
                controlParents = frontierOf(control.spaceId.roomId),
                roomParents = roomParents,
                candidates = (listOf(local) + admins).distinct().take(MAX_WIRE_ID_LIST),
                nameHint = hint,
            ),
        )
    }

    private suspend fun frontierOf(roomId: RoomId): List<MessageId> =
        messageRepository.findRoomFrontier(roomId).map { it.payload.messageId }.take(MAX_WIRE_ID_LIST)

    private fun defaultRoleReads(control: ControlView, view: RoomView): Boolean =
        AccessBit.READ in control.catalog.access[view.roomId to control.defaultRoleId].orEmpty()

    override suspend fun acceptOffer(spaceId: SpaceId, inviter: AccountId): SpaceEventOutcome {
        val offer = spaceRepository.offer(spaceId, inviter)?.takeIf { it.controlParents.isNotEmpty() }
            ?: return SpaceEventOutcome.Refused(SpaceEventRefusal.OfferNotFound)
        val local = localIdentity.getLocalAccountId()
        when (roomRepository.memberRowOf(spaceId.roomId, local)?.status) {
            RoomMemberStatus.BANNED -> return SpaceEventOutcome.Refused(SpaceEventRefusal.Banned)
            RoomMemberStatus.ACTIVE -> return SpaceEventOutcome.Published
            RoomMemberStatus.INVITED, RoomMemberStatus.REMOVED, null -> Unit
        }
        // Accepting again while the first join is on its way joins nothing twice.
        if (hasOutstandingJoin(
                roomRepository,
                messageRepository,
                spaceId.roomId,
                local
            )
        ) return SpaceEventOutcome.Published
        projector.publishControlJoin(spaceId, offer.controlParents, offer.candidates.toSet() - local)
        requestRefresh()
        return SpaceEventOutcome.Published
    }

    override suspend fun dismissOffer(spaceId: SpaceId, inviter: AccountId) = offerInbox.dismiss(spaceId, inviter)

    // ------------------------------------------------------------------
    // Membership
    // ------------------------------------------------------------------

    override suspend fun leave(spaceId: SpaceId, successor: AccountId?): SpaceEventOutcome =
        actWriting(spaceId, Authority.MEMBER) { gate ->
            val control = gate.control
            val isOwner = control.members[gate.local]?.role == RoomMemberRole.OWNER
            if (isOwner) {
                val heir = successor?.let { control.members[it] }
                if (successor == null || successor == gate.local || heir?.status != RoomMemberStatus.ACTIVE) {
                    return@actWriting SpaceEventRefusal.InvalidSuccessor
                }
            } else if (successor != null) {
                return@actWriting SpaceEventRefusal.InvalidSuccessor
            }
            projector.publishMemberRemove(spaceId.roomId, gate.local, successor)
            null
        }

    override suspend fun kick(spaceId: SpaceId, target: AccountId): SpaceEventOutcome =
        actWriting(spaceId, Authority.ADMIN) { gate ->
            val row = gate.control.members[target]
            if (row?.status != RoomMemberStatus.ACTIVE || target == gate.local) return@actWriting SpaceEventRefusal.TargetNotEligible
            if (row.role == RoomMemberRole.OWNER) return@actWriting SpaceEventRefusal.OwnerIrrevocable
            projector.publishMemberRemove(spaceId.roomId, target)
            null
        }

    override suspend fun ban(spaceId: SpaceId, target: AccountId): SpaceEventOutcome =
        actWriting(spaceId, Authority.ADMIN) { gate ->
            val row = gate.control.members[target]
            if (row?.role == RoomMemberRole.OWNER) return@actWriting SpaceEventRefusal.OwnerIrrevocable
            if (row?.status == RoomMemberStatus.BANNED || target == gate.local) return@actWriting SpaceEventRefusal.TargetNotEligible
            if (row == null && identityReader.getAccountIdentity(target) == null) return@actWriting SpaceEventRefusal.UnknownAccount
            projector.publishMemberBan(spaceId.roomId, target)
            null
        }

    override suspend fun unban(spaceId: SpaceId, target: AccountId): SpaceEventOutcome =
        actWriting(spaceId, Authority.ADMIN) { gate ->
            if (gate.control.members[target]?.status != RoomMemberStatus.BANNED) {
                return@actWriting SpaceEventRefusal.TargetNotEligible
            }
            projector.publishMemberUnban(spaceId.roomId, target)
            null
        }

    override suspend fun withdrawInvite(spaceId: SpaceId, target: AccountId): SpaceEventOutcome =
        actWriting(spaceId, Authority.ADMIN) { gate ->
            if (gate.control.members[target]?.status != RoomMemberStatus.INVITED) {
                return@actWriting SpaceEventRefusal.TargetNotEligible
            }
            projector.publishMemberRemove(spaceId.roomId, target)
            null
        }

    override suspend fun grantAdmin(spaceId: SpaceId, target: AccountId): SpaceEventOutcome =
        actWriting(spaceId, Authority.ADMIN) { gate ->
            val row = gate.control.members[target]
            if (row?.status != RoomMemberStatus.ACTIVE || row.role != RoomMemberRole.MEMBER) {
                return@actWriting SpaceEventRefusal.TargetNotEligible
            }
            projector.publishAddAdmin(spaceId.roomId, target)
            null
        }

    override suspend fun revokeAdmin(spaceId: SpaceId, target: AccountId): SpaceEventOutcome =
        actWriting(spaceId, Authority.ADMIN) { gate ->
            val row = gate.control.members[target]
            if (row?.role == RoomMemberRole.OWNER) return@actWriting SpaceEventRefusal.OwnerIrrevocable
            if (row?.status != RoomMemberStatus.ACTIVE || row.role != RoomMemberRole.ADMIN) {
                return@actWriting SpaceEventRefusal.TargetNotEligible
            }
            projector.publishRemoveAdmin(spaceId.roomId, target)
            null
        }

    // ------------------------------------------------------------------
    // Authorization and outcome plumbing
    // ------------------------------------------------------------------

    private enum class Authority { MEMBER, ADMIN, OWNER }

    private sealed interface Gate {
        /** The space is known and the local account holds the required [Authority] in it. */
        data class Open(val control: ControlView, val local: AccountId) : Gate

        data class Closed(val reason: SpaceEventRefusal) : Gate
    }

    private suspend fun authorize(spaceId: SpaceId, authority: Authority): Gate {
        val control = views.control(spaceId) ?: return Gate.Closed(SpaceEventRefusal.SpaceNotFound)
        val local = localIdentity.getLocalAccountId()
        val row: RoomMember? = control.members[local]
        val refusal = when {
            row?.status == RoomMemberStatus.BANNED -> SpaceEventRefusal.Banned
            row?.status != RoomMemberStatus.ACTIVE -> SpaceEventRefusal.NotMember
            authority == Authority.ADMIN && row.role == RoomMemberRole.MEMBER -> SpaceEventRefusal.NotAdmin
            authority == Authority.OWNER && row.role != RoomMemberRole.OWNER -> SpaceEventRefusal.NotOwner
            else -> return Gate.Open(control, local)
        }
        return Gate.Closed(refusal)
    }

    /**
     * Runs [body] for an authorized local account: it returns the refusal that stops it before any write, or
     * null once it has written. A frontier that cannot chain refuses with [SpaceEventRefusal.HistoryIncomplete].
     */
    private suspend fun act(
        spaceId: SpaceId,
        authority: Authority,
        body: suspend (Gate.Open) -> SpaceEventRefusal?,
    ): SpaceEventOutcome {
        val open = when (val gate = authorize(spaceId, authority)) {
            is Gate.Closed -> return SpaceEventOutcome.Refused(gate.reason)
            is Gate.Open -> gate
        }
        val refusal = try {
            body(open)
        } catch (_: DagException.FrontierUnavailable) {
            historyIncomplete(spaceId)
        }
        if (refusal != null) return SpaceEventOutcome.Refused(refusal)
        requestRefresh()
        return SpaceEventOutcome.Published
    }

    /** [act] for a body that writes only the control room: a reconcile pass then writes the room events it implies. */
    private suspend fun actWriting(
        spaceId: SpaceId,
        authority: Authority,
        body: suspend (Gate.Open) -> SpaceEventRefusal?,
    ): SpaceEventOutcome {
        val outcome = act(spaceId, authority, body)
        if (outcome == SpaceEventOutcome.Published) reconcile(spaceId)
        return outcome
    }

    /** The pass is also queued by the control commit, so a failure here is logged, never thrown after the write. */
    private suspend fun reconcile(spaceId: SpaceId) {
        guarded(
            component = LogComponent.ORCHESTRATOR,
            event = LogEvent.SPACE_RECONCILED,
            message = "Space reconcile pass after a space action failed",
            fields = mapOf("spaceId" to spaceId.roomId),
        ) { spaceReconciler.reconcile(spaceId) }
    }

    private fun historyIncomplete(spaceId: SpaceId): SpaceEventRefusal {
        AppLog.warn(
            component = LogComponent.ORCHESTRATOR,
            event = LogEvent.APPEND_REFUSED,
            message = "Space action refused — a room holds messages but its chainable frontier is empty",
            fields = mapOf("spaceId" to spaceId.roomId),
        )
        return SpaceEventRefusal.HistoryIncomplete
    }

    private companion object {
        /** A target already in the room's circle: active, or invited and holding an offer. */
        val HELD_STATUSES: Set<RoomMemberStatus?> = setOf(RoomMemberStatus.ACTIVE, RoomMemberStatus.INVITED)
    }
}
