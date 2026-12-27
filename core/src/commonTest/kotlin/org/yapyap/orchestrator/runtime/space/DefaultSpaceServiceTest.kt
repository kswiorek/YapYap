package org.yapyap.orchestrator.runtime.space

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.io.files.Path
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.ServiceWorld
import org.yapyap.orchestrator.dag.DagException
import org.yapyap.orchestrator.dag.RoomCreatedDraft
import org.yapyap.orchestrator.dag.SpaceIds
import org.yapyap.orchestrator.file.FileSource
import org.yapyap.orchestrator.file.ProfileImageImporter
import org.yapyap.orchestrator.file.io.FileAccess
import org.yapyap.orchestrator.metadata.MetadataSubject
import org.yapyap.orchestrator.metadata.StoredMediaRef
import org.yapyap.orchestrator.runtime.CreateResult
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.account.ImageRefusal
import org.yapyap.orchestrator.runtime.account.ProfileImageChange
import org.yapyap.orchestrator.runtime.message.PickedFile
import org.yapyap.orchestrator.space.DefaultSpaceOfferInbox
import org.yapyap.orchestrator.space.RoomSettingEntries
import org.yapyap.orchestrator.space.SpaceDesiredState
import org.yapyap.orchestrator.space.SpaceJoins
import org.yapyap.orchestrator.space.SpaceViewReader
import org.yapyap.orchestrator.store.Room
import org.yapyap.orchestrator.store.RoomMember
import org.yapyap.orchestrator.store.RoomSettings
import org.yapyap.orchestrator.store.SpaceCatalog
import org.yapyap.orchestrator.store.StoredSpaceOffer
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
import org.yapyap.protocol.envelopes.MediaEntry
import org.yapyap.protocol.envelopes.MediaRef
import org.yapyap.protocol.envelopes.MediaSize
import org.yapyap.protocol.envelopes.MetadataEntry
import org.yapyap.protocol.envelopes.RoomEventPayload
import org.yapyap.protocol.envelopes.SettingEntry
import org.yapyap.protocol.envelopes.SpaceOfferPayload
import org.yapyap.routing.router.MessageAck
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.RecordingOutgoingAttachments
import org.yapyap.testfixtures.RoomWrite
import org.yapyap.testfixtures.RoomWriteKind
import org.yapyap.testfixtures.fileIdOfName
import org.yapyap.testfixtures.testFileAccess
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * The space service against the real stores and a recording projector: refusals write nothing, and every action
 * writes the control room before any room event, the room events citing the control node.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DefaultSpaceServiceTest {

    private val local = AccountId("space-local")
    private val spaceOwner = AccountId("space-owner")
    private val admin = AccountId("space-admin")
    private val member = AccountId("space-member")
    private val invited = AccountId("space-invited")
    private val banned = AccountId("space-banned")
    private val outsider = AccountId("space-outsider")
    private val stranger = AccountId("space-stranger")

    private val spaceId = SpaceId(RoomId(Uuid.parse("6f1c2a3e-0000-4000-8000-0000000000c0")))
    private val chat = RoomId(Uuid.parse("6f1c2a3e-0000-4000-8000-0000000000c1"))
    private val staff = RoomId(Uuid.parse("6f1c2a3e-0000-4000-8000-0000000000c2"))
    private val unlinked = RoomId(Uuid.parse("6f1c2a3e-0000-4000-8000-0000000000c3"))

    private val everyone = setOf(AccessBit.READ, AccessBit.WRITE, AccessBit.REACT)

    private var controlRows = emptyList<RoomMember>()
    private var controlSettings = RoomSettings(emptySet(), JoinPolicy.CLOSED, archived = false, cause = null)

    private val world = ServiceWorld(localAccount = local)
    private val crypto = world.crypto
    private val messages = world.stores.messages
    private val rooms = world.stores.rooms
    private val spaceRepository = world.stores.spaces
    private val metadata = world.stores.metadata
    private val journal = mutableListOf<Any>()
    private val config = MutableStateFlow(OrchestratorConfig())
    private val inbox = DefaultSpaceOfferInbox(
        spaceRepository, rooms, world.stores.identity, world.identities, config, FakeClock(epochStart),
    )
    private val reconciler = RecordingSpaceReconciler(journal)
    private val offerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    private val attachments = RecordingOutgoingAttachments()

    /** Sizes of the pickable sources; a path absent here is unreadable. */
    private val sourceSizes = mutableMapOf<String, Long>()
    private val fileAccess = object : FileAccess by testFileAccess() {
        override suspend fun size(source: FileSource): Long? = sourceSizes[(source as FileSource.LocalPath).path.name]
    }

    private val service = DefaultSpaceService(
        projector = world.roomEvents,
        joins = SpaceJoins(rooms, messages),
        views = SpaceViewReader(rooms, spaceRepository, crypto),
        roomRepository = rooms,
        messageRepository = messages,
        spaceRepository = spaceRepository,
        metadata = metadata,
        offerInbox = inbox,
        messageCarrier = world.carrier,
        identityReader = world.stores.identity,
        localIdentity = world.identities,
        orchestratorConfig = config,
        spaceReconciler = reconciler,
        imageImporter = ProfileImageImporter(attachments, fileAccess, MutableStateFlow(1000L)),
    )

    /** What a test does besides when the space is created, before the node of the creation is appended. */
    private var onSpaceCreated: suspend (RoomId) -> Unit = {}

    /** Commits what a control write folds to; off unless a test calls [foldControlWrites]. */
    private var foldControl: suspend (RoomWrite) -> Unit = {}

    init {
        world.roomEvents.afterPublish = { write ->
            appendNode(write)
            journal += write
            foldControl(write)
        }
        world.carrier.onSendOffer = { target, offer -> journal += SentOffer(target, offer) }
    }

    @AfterTest
    fun close() {
        offerScope.cancel()
        world.close()
    }

    private val writes get() = world.roomEvents.writes
    private fun kinds(): List<RoomWriteKind> = writes.map { it.kind }
    private val offers get() = journal.filterIsInstance<SentOffer>()
    private val reconciles get() = journal.filterIsInstance<Reconciled>()

    /**
     * Appends the node a publish leaves in the log, on top of the room's frontier, so the frontiers the service reads
     * are real. A join is stored as the real orphan `MemberJoin` the service reads back as outstanding.
     */
    private suspend fun appendNode(write: RoomWrite) {
        if (write.kind == RoomWriteKind.SPACE_CREATED) onSpaceCreated(write.roomId)
        if (rooms.roomOf(write.roomId) == null) {
            rooms.ensureRoomExists(write.roomId, RoomType.TEXT_CHANNEL, "created")
        }
        if (write.kind == RoomWriteKind.MEMBER_JOIN) {
            val (parents, _) = write.detail as Pair<*, *>
            world.event(
                write.roomId, local, prevIds = (parents as List<*>).filterIsInstance<MessageId>(),
                id = write.id, orphaned = true,
            )
        } else {
            append(write.roomId, write.id)
        }
    }

    private suspend fun append(roomId: RoomId, id: MessageId = MessageId(Uuid.random())) {
        world.text(roomId, local, prevIds = world.frontier(roomId), id = id)
    }

    private suspend fun seedAccounts(accounts: Iterable<AccountId>) {
        for (account in accounts) world.account(account)
    }

    private fun bitsOf(role: RoomMemberRole, status: RoomMemberStatus): Set<AccessBit> = when {
        status != RoomMemberStatus.ACTIVE -> emptySet()
        role == RoomMemberRole.MEMBER -> everyone
        else -> AccessBit.entries.toSet()
    }

    private fun row(account: AccountId, role: RoomMemberRole, status: RoomMemberStatus = RoomMemberStatus.ACTIVE) =
        RoomMember(account, role, status, accessBits = bitsOf(role, status))

    /**
     * A space of an owner, an admin, a member, an invitee and a banned account, with [localRole] for the local
     * account (the owner itself for `OWNER`). Its `chat` room is read by everyone; `staff` only by admins.
     */
    private suspend fun seed(
        localRole: RoomMemberRole = RoomMemberRole.OWNER,
        localStatus: RoomMemberStatus = RoomMemberStatus.ACTIVE,
        joinPolicy: JoinPolicy = JoinPolicy.CLOSED,
    ) {
        seedAccounts(listOf(local, spaceOwner, admin, member, invited, banned, outsider))
        val owner = if (localRole == RoomMemberRole.OWNER) local else spaceOwner
        val localRow = row(local, localRole, localStatus)
        val others = listOf(
            row(admin, RoomMemberRole.ADMIN),
            row(member, RoomMemberRole.MEMBER),
            row(invited, RoomMemberRole.MEMBER, RoomMemberStatus.INVITED),
            row(banned, RoomMemberRole.MEMBER, RoomMemberStatus.BANNED),
        )
        val controlMembers =
            listOf(row(owner, RoomMemberRole.OWNER)) + (if (local == owner) emptyList() else listOf(localRow)) + others
        controlRows = controlMembers
        controlSettings = controlSettings.copy(joinPolicy = joinPolicy)
        val defaultRole = SpaceIds.defaultRoleId(crypto, spaceId)
        commitControl(
            SpaceCatalog(
                links = mapOf(chat to RoomType.TEXT_CHANNEL, staff to RoomType.VOICE_CHANNEL),
                access = mapOf((chat to defaultRole) to everyone),
                archivedRooms = emptySet(),
                formerOwners = emptySet(),
                roles = emptyList(),
                assignments = emptyMap(),
            ),
        )
        val roomSettings = RoomSettings(setOf(AccessBit.WRITE, AccessBit.REACT), JoinPolicy.CLOSED, false, null)
        val chatMembers =
            listOf(row(owner, RoomMemberRole.OWNER)) + (if (local == owner) emptyList() else listOf(localRow)) +
                    listOf(
                        row(admin, RoomMemberRole.ADMIN),
                        row(member, RoomMemberRole.MEMBER),
                        row(invited, RoomMemberRole.MEMBER, RoomMemberStatus.INVITED)
                    )
        commitSpaceRoom(chat, "chat", RoomType.TEXT_CHANNEL, roomSettings, chatMembers)
        val staffMembers = listOf(row(owner, RoomMemberRole.OWNER), row(admin, RoomMemberRole.ADMIN)) +
                (if (local != owner && localRole == RoomMemberRole.ADMIN) listOf(localRow) else emptyList())
        commitSpaceRoom(
            staff, "staff", RoomType.VOICE_CHANNEL, roomSettings.copy(defaultBits = emptySet()), staffMembers,
        )
        for (id in listOf(spaceId.roomId, chat, staff)) append(id)
    }

    private suspend fun commitControl(catalog: SpaceCatalog? = null) = world.commitRoom(
        spaceId.roomId, RoomType.SPACE_CONTROL, controlRows, name = "Space", settings = controlSettings,
        catalog = catalog,
    )

    private suspend fun commitSpaceRoom(
        roomId: RoomId,
        name: String,
        type: RoomType,
        settings: RoomSettings,
        members: List<RoomMember>,
    ) = world.commitRoom(roomId, type, members, name = name, space = spaceId, settings = settings)

    private suspend fun updateCatalog(change: (SpaceCatalog) -> SpaceCatalog) =
        world.catalog(spaceId, change(spaceRepository.catalogOf(spaceId)))

    /**
     * Commits what the control room's fold would after each control write, as far as the tests below read it:
     * the default role's access, a room's archive intent, and the space's join policy and archive.
     */
    private fun foldControlWrites() {
        foldControl = { written ->
            when (written.kind) {
                RoomWriteKind.SPACE_ROOM_ACCESS -> {
                    val (room, role, bits) = written.detail as Triple<*, *, *>
                    val granted = (bits as Set<*>).filterIsInstance<AccessBit>().toSet()
                    updateCatalog { it.copy(access = it.access + ((room as RoomId to role as RoleId) to granted)) }
                }

                RoomWriteKind.SPACE_ROOM_SETTING -> {
                    val (room, setting) = written.detail as Pair<*, *>
                    val archived = (setting as SettingEntry).value != null
                    updateCatalog {
                        val changed = setOf(room as RoomId)
                        val rooms = if (archived) it.archivedRooms + changed else it.archivedRooms - changed
                        it.copy(archivedRooms = rooms)
                    }
                }

                RoomWriteKind.SETTING -> if (written.roomId == spaceId.roomId) {
                    val setting = written.detail as SettingEntry
                    controlSettings = when (setting.key) {
                        "joinPolicy" -> controlSettings.copy(
                            joinPolicy = if (setting.value == "open") JoinPolicy.OPEN else JoinPolicy.CLOSED,
                        )
                        else -> controlSettings.copy(archived = setting.value != null)
                    }
                    commitControl()
                }

                else -> Unit
            }
        }
    }

    // --- refusals ------------------------------------------------------------------------------------------

    private enum class Needs { MEMBER, ADMIN, OWNER }

    /** A call on a space with arguments that apply once [seedApplicable] ran and the local account may make it. */
    private class Action(val name: String, val needs: Needs, val run: suspend (SpaceId) -> Outcome<SpaceEventRefusal>)

    private val actions = listOf(
        Action("kick", Needs.ADMIN) { service.kick(it, member) },
        Action("ban", Needs.ADMIN) { service.ban(it, member) },
        Action("unban", Needs.ADMIN) { service.unban(it, banned) },
        Action("withdrawInvite", Needs.ADMIN) { service.withdrawInvite(it, invited) },
        Action("grantAdmin", Needs.ADMIN) { service.grantAdmin(it, member) },
        Action("revokeAdmin", Needs.ADMIN) { service.revokeAdmin(it, admin) },
        Action("invite", Needs.ADMIN) { service.invite(it, outsider) },
        Action("createRoom", Needs.ADMIN) {
            outcomeOf(service.createRoom(it, "new", RoomType.TEXT_CHANNEL, everyone))
        },
        Action("setRoleAccess", Needs.ADMIN) { service.setRoleAccess(it, chat, defaultRole(), everyone) },
        Action("setRoomArchived", Needs.ADMIN) { service.setRoomArchived(it, chat, archived = true) },
        Action("setRoomMetadata", Needs.ADMIN) { service.setRoomMetadata(it, chat, mapOf("category" to "x")) },
        Action("setJoinPolicy", Needs.ADMIN) { service.setJoinPolicy(it, JoinPolicy.OPEN) },
        Action("setSpaceMetadata", Needs.ADMIN) { service.setSpaceMetadata(it, mapOf("name" to "Renamed")) },
        Action("setSpaceMedia", Needs.ADMIN) {
            service.setSpaceMedia(it, mapOf(SpaceMediaKeys.ICON to picture("icon.png")))
        },
        Action("createRole", Needs.ADMIN) { outcomeOf(service.createRole(it, mapOf("name" to "Staff"))) },
        Action("setRoleMetadata", Needs.ADMIN) { service.setRoleMetadata(it, customRole, mapOf("name" to "x")) },
        Action("assignRole", Needs.ADMIN) { service.assignRole(it, admin, customRole) },
        Action("unassignRole", Needs.ADMIN) { service.unassignRole(it, member, customRole) },
        Action("deleteRole", Needs.ADMIN) { service.deleteRole(it, customRole) },
        Action("archiveSpace", Needs.OWNER) { service.archiveSpace(it) },
        Action("unarchiveSpace", Needs.OWNER) { service.unarchiveSpace(it) },
        Action("leave", Needs.MEMBER) { service.leave(it, admin.takeIf { _ -> ownerIsLocal }) },
    )

    /** `leave` names a successor only as the owner. */
    private var ownerIsLocal = false

    private fun outcomeOf(result: CreateResult<*, SpaceEventRefusal>): Outcome<SpaceEventRefusal> = when (result) {
        is CreateResult.Refused -> Outcome.Refused(result.reason)
        is CreateResult.Created -> Outcome.Published
    }

    private suspend fun seedApplicable(
        localRole: RoomMemberRole = RoomMemberRole.OWNER,
        localStatus: RoomMemberStatus = RoomMemberStatus.ACTIVE,
        joinPolicy: JoinPolicy = JoinPolicy.CLOSED,
    ) {
        ownerIsLocal = localRole == RoomMemberRole.OWNER
        seed(localRole, localStatus, joinPolicy)
        withCustomRole(member)
    }

    private fun assertNothingDone(case: String) {
        assertTrue(writes.isEmpty(), "$case: a refusal writes nothing, wrote $writes")
        assertTrue(offers.isEmpty(), case)
        assertTrue(reconciles.isEmpty(), "$case: a refusal reconciles nothing")
    }

    private fun assertRefused(reason: SpaceEventRefusal, outcome: Outcome<SpaceEventRefusal>, case: String) {
        assertEquals(Outcome.Refused(reason), outcome, case)
        assertNothingDone(case)
    }

    private suspend fun assertEachRefused(
        reason: SpaceEventRefusal,
        vararg cases: Pair<String, suspend () -> Outcome<SpaceEventRefusal>>,
    ) {
        for ((case, run) in cases) assertRefused(reason, run(), case)
    }

    private suspend fun assertActionsRefused(
        reason: SpaceEventRefusal,
        space: SpaceId = spaceId,
        of: List<Action> = actions,
    ) {
        for (action in of) assertRefused(reason, action.run(space), action.name)
        if (reason != SpaceEventRefusal.HistoryIncomplete) {
            assertTrue(attachments.prepareCalls.isEmpty(), "no picture is imported for a call refused up front")
        }
    }

    @Test
    fun actions_unknownSpace_areRefusedSpaceNotFound() = runTest {
        seedApplicable()

        assertActionsRefused(SpaceEventRefusal.SpaceNotFound, space = SpaceId(RoomId(Uuid.random())))
    }

    @Test
    fun actions_localNotInTheSpace_areRefusedNotMember() = runTest {
        seedApplicable(localRole = RoomMemberRole.MEMBER, localStatus = RoomMemberStatus.REMOVED)

        assertActionsRefused(SpaceEventRefusal.NotMember)
    }

    @Test
    fun actions_localBanned_areRefusedBanned() = runTest {
        seedApplicable(localRole = RoomMemberRole.MEMBER, localStatus = RoomMemberStatus.BANNED)

        assertActionsRefused(SpaceEventRefusal.Banned)
    }

    @Test
    fun adminActions_plainMember_areRefusedNotAdmin() = runTest {
        seedApplicable(localRole = RoomMemberRole.MEMBER)

        assertActionsRefused(SpaceEventRefusal.NotAdmin, of = actions.filter { it.needs == Needs.ADMIN })
    }

    @Test
    fun ownerActions_admin_areRefusedNotOwner() = runTest {
        seedApplicable(localRole = RoomMemberRole.ADMIN)

        assertActionsRefused(SpaceEventRefusal.NotOwner, of = actions.filter { it.needs == Needs.OWNER })
    }

    @Test
    fun actions_unchainableFrontier_areRefusedHistoryIncomplete() = runTest {
        seedApplicable()
        world.roomEvents.onPublish = { throw DagException.FrontierUnavailable(it.roomId) }

        assertActionsRefused(SpaceEventRefusal.HistoryIncomplete)
        assertRefused(SpaceEventRefusal.HistoryIncomplete, outcomeOf(service.createSpace("Club")), "createSpace")
    }

    @Test
    fun roomActions_unlinkedRoom_areRefusedRoomNotFound() = runTest {
        seed()

        assertEachRefused(
            SpaceEventRefusal.RoomNotFound,
            "setRoleAccess" to { service.setRoleAccess(spaceId, unlinked, defaultRole(), everyone) },
            "setRoomMetadata" to { service.setRoomMetadata(spaceId, unlinked, mapOf("category" to "x")) },
            "setRoomArchived" to { service.setRoomArchived(spaceId, unlinked, archived = true) },
        )
    }

    @Test
    fun roleActions_unknownOrFixedRole_areRefusedRoleNotFound() = runTest {
        seedApplicable()

        assertEachRefused(
            SpaceEventRefusal.RoleNotFound,
            "setRoleAccess unknown" to { service.setRoleAccess(spaceId, chat, unknownRole, everyone) },
            "setRoleMetadata unknown" to { service.setRoleMetadata(spaceId, unknownRole, mapOf("name" to "x")) },
            "assignRole unknown" to { service.assignRole(spaceId, member, unknownRole) },
            "assignRole default" to { service.assignRole(spaceId, member, defaultRole()) },
            "unassignRole unknown" to { service.unassignRole(spaceId, member, unknownRole) },
            "unassignRole default" to { service.unassignRole(spaceId, member, defaultRole()) },
            "deleteRole default" to { service.deleteRole(spaceId, defaultRole()) },
            "deleteRole unknown" to { service.deleteRole(spaceId, unknownRole) },
        )
    }

    @Test
    fun actions_ineligibleTarget_areRefusedTargetNotEligible() = runTest {
        seedApplicable(joinPolicy = JoinPolicy.OPEN)

        assertEachRefused(
            SpaceEventRefusal.TargetNotEligible,
            "assignRole invited" to { service.assignRole(spaceId, invited, customRole) },
            "assignRole banned" to { service.assignRole(spaceId, banned, customRole) },
            "assignRole outsider" to { service.assignRole(spaceId, outsider, customRole) },
            "assignRole holder" to { service.assignRole(spaceId, member, customRole) },
            "unassignRole non-holder" to { service.unassignRole(spaceId, admin, customRole) },
            "invite member" to { service.invite(spaceId, member) },
            "invite banned" to { service.invite(spaceId, banned) },
            "shareOffer member" to { service.shareOffer(spaceId, member) },
            "kick outsider" to { service.kick(spaceId, outsider) },
            "kick invited" to { service.kick(spaceId, invited) },
            "ban banned" to { service.ban(spaceId, banned) },
            "unban member" to { service.unban(spaceId, member) },
            "withdrawInvite member" to { service.withdrawInvite(spaceId, member) },
            "grantAdmin admin" to { service.grantAdmin(spaceId, admin) },
            "grantAdmin invited" to { service.grantAdmin(spaceId, invited) },
            "revokeAdmin member" to { service.revokeAdmin(spaceId, member) },
        )
    }

    @Test
    fun actions_onTheOwner_areRefusedOwnerIrrevocable() = runTest {
        seed(localRole = RoomMemberRole.ADMIN)

        assertEachRefused(
            SpaceEventRefusal.OwnerIrrevocable,
            "kick" to { service.kick(spaceId, spaceOwner) },
            "ban" to { service.ban(spaceId, spaceOwner) },
            "revokeAdmin" to { service.revokeAdmin(spaceId, spaceOwner) },
        )
    }

    @Test
    fun actions_unknownAccount_areRefusedUnknownAccount() = runTest {
        seed()

        assertEachRefused(
            SpaceEventRefusal.UnknownAccount,
            "createSpace invitee" to { outcomeOf(service.createSpace("Club", setOf(stranger))) },
            "invite" to { service.invite(spaceId, stranger) },
            "ban without a row" to { service.ban(spaceId, stranger) },
        )
    }

    @Test
    fun actions_blankName_areRefusedInvalidName() = runTest {
        seed()

        assertEachRefused(
            SpaceEventRefusal.InvalidName,
            "createSpace" to { outcomeOf(service.createSpace("   ")) },
            "createRoom" to { outcomeOf(service.createRoom(spaceId, " ", RoomType.TEXT_CHANNEL, everyone)) },
            "createRole" to { outcomeOf(service.createRole(spaceId, mapOf("name" to " "))) },
            "setSpaceMetadata" to { service.setSpaceMetadata(spaceId, mapOf("name" to " ")) },
        )
    }

    @Test
    fun actions_badMetadata_areRefusedInvalidMetadata() = runTest {
        seedApplicable()
        val overBudget = "x".repeat(config.value.metadataBudgetBytes)

        assertEachRefused(
            SpaceEventRefusal.InvalidMetadata,
            "createRole key" to { outcomeOf(service.createRole(spaceId, mapOf("Bad Key" to "x"))) },
            "setRoleMetadata key" to { service.setRoleMetadata(spaceId, customRole, mapOf("Bad Key" to "x")) },
            "setSpaceMetadata key" to { service.setSpaceMetadata(spaceId, mapOf("Bad Key" to "x")) },
            "setSpaceMetadata budget" to { service.setSpaceMetadata(spaceId, mapOf("topic" to overBudget)) },
            "setSpaceMedia key" to { service.setSpaceMedia(spaceId, mapOf("Bad Key" to ProfileImageChange.Remove)) },
        )
    }

    @Test
    fun leave_ownerWithoutAnActiveSuccessor_isRefusedInvalidSuccessor() = runTest {
        seed()

        assertEachRefused(
            SpaceEventRefusal.InvalidSuccessor,
            "none" to { service.leave(spaceId) },
            "invitee" to { service.leave(spaceId, invited) },
            "itself" to { service.leave(spaceId, local) },
        )
    }

    @Test
    fun leave_memberNamingASuccessor_isRefusedInvalidSuccessor() = runTest {
        seed(localRole = RoomMemberRole.MEMBER)

        assertRefused(SpaceEventRefusal.InvalidSuccessor, service.leave(spaceId, admin), "member")
    }

    // --- creation ------------------------------------------------------------------------------------------

    @Test
    fun createSpace_withInvitee_createsThenInvitesThenSendsTheOffer() = runTest {
        seed()
        val fresh = SpaceId(RoomId(Uuid.random()))
        world.roomEvents.nextSpaceId = fresh
        onSpaceCreated = { roomId ->
            world.commitRoom(roomId, RoomType.SPACE_CONTROL, listOf(row(local, RoomMemberRole.OWNER)), name = "Club")
        }

        val result = service.createSpace("  Club  ", setOf(outsider))

        assertEquals(CreateResult.Created(fresh), result)
        assertEquals(listOf(RoomWriteKind.SPACE_CREATED, RoomWriteKind.MEMBER_INVITE), kinds())
        assertEquals("Club", writes.first().detail)
        assertEquals(
            listOf(RoomWrite::class, RoomWrite::class, Reconciled::class, SentOffer::class, Reconciled::class),
            journal.map { it::class },
        )
        assertEquals(outsider, offers.single().target)
    }

    @Test
    fun createRoom_controlType_isRefusedInvalidRoomType() = runTest {
        seed()

        assertEquals(
            CreateResult.Refused(SpaceEventRefusal.InvalidRoomType),
            service.createRoom(spaceId, "nested", RoomType.SPACE_CONTROL, everyone),
        )
    }

    @Test
    fun createRoom_owner_writesGenesisThenAccessThenLinkThenReconciles() = runTest {
        seed()
        val created = RoomId(Uuid.random())
        world.roomEvents.nextRoomId = created

        val result = service.createRoom(spaceId, " new ", RoomType.TEXT_CHANNEL, everyone)

        assertEquals(CreateResult.Created(created), result)
        assertEquals(
            listOf(RoomWriteKind.ROOM_CREATED, RoomWriteKind.SPACE_ROOM_ACCESS, RoomWriteKind.SPACE_ROOM_LINK),
            kinds(),
        )
        val link = writes.single { it.kind == RoomWriteKind.SPACE_ROOM_LINK }
        assertEquals(created to RoomType.TEXT_CHANNEL, link.detail)
        assertEquals(Reconciled(spaceId), journal.last())
    }

    @Test
    fun createRoom_owner_genesisCarriesOwnerSpaceMembersBansAndSettings() = runTest {
        seed()

        service.createRoom(spaceId, "new", RoomType.VOICE_CHANNEL, everyone)

        val draft = assertIs<RoomCreatedDraft>(writes.first().detail)
        assertEquals(spaceId, draft.spaceId)
        assertEquals(local, draft.owner)
        assertEquals("new", draft.roomName)
        assertEquals(RoomType.VOICE_CHANNEL, draft.roomType)
        assertEquals(setOf(local, admin, member), draft.memberAccountIds)
        assertEquals(listOf(banned), draft.bans)
        assertEquals(
            listOf(RoomSettingEntries.defaultBits(everyone), RoomSettingEntries.joinPolicy(JoinPolicy.CLOSED)),
            draft.settings,
        )
    }

    @Test
    fun createRoom_freshRoom_genesisEqualsItsDesiredState() = runTest {
        seed()
        val created = RoomId(Uuid.random())
        world.roomEvents.nextRoomId = created

        service.createRoom(spaceId, "new", RoomType.TEXT_CHANNEL, everyone)

        val draft = assertIs<RoomCreatedDraft>(writes.first().detail)
        val control = SpaceViewReader(rooms, spaceRepository, crypto).control(spaceId)!!
        val linked = control.copy(
            catalog = control.catalog.copy(
                access = control.catalog.access + ((created to control.defaultRoleId) to everyone),
            ),
        )
        val desired = SpaceDesiredState.desiredRoom(
            linked,
            Room(created, spaceId, RoomType.TEXT_CHANNEL, "new", RoomSettings.STANDALONE),
        )
        assertEquals(desired.accountsWith(RoomMemberStatus.ACTIVE).toSet(), draft.memberAccountIds)
        assertEquals(desired.accountsWith(RoomMemberStatus.BANNED), draft.bans)
        assertEquals(
            listOf(
                RoomSettingEntries.defaultBits(desired.defaultBits),
                RoomSettingEntries.joinPolicy(desired.joinPolicy)
            ),
            draft.settings,
        )
    }

    @Test
    fun createRoom_withoutRead_genesisHoldsOnlyAdmins() = runTest {
        seed()

        service.createRoom(spaceId, "staff only", RoomType.TEXT_CHANNEL, emptySet())

        val draft = assertIs<RoomCreatedDraft>(writes.first().detail)
        assertEquals(setOf(local, admin), draft.memberAccountIds)
    }

    @Test
    fun createRoom_moreMembersThanTheGenesisHolds_ownerAndAuthorStayInIt() = runTest {
        seed(localRole = RoomMemberRole.ADMIN)
        val crowd = (0 until MAX_ROOM_CREATED_MEMBERS + 5).map { row(AccountId("crowd-$it"), RoomMemberRole.MEMBER) }
        seedAccounts(crowd.map { it.accountId })
        controlRows = controlRows + crowd
        commitControl()

        service.createRoom(spaceId, "new", RoomType.TEXT_CHANNEL, everyone)

        val draft = assertIs<RoomCreatedDraft>(writes.first().detail)
        assertEquals(MAX_ROOM_CREATED_MEMBERS, draft.memberAccountIds.size)
        assertTrue(spaceOwner in draft.memberAccountIds && local in draft.memberAccountIds)
        assertEquals(
            controlRows.count { it.status == RoomMemberStatus.ACTIVE } - MAX_ROOM_CREATED_MEMBERS,
            writes.count { it.kind == RoomWriteKind.MEMBER_ADD },
        )
    }

    @Test
    fun createRoom_moreBansThanTheGenesisHolds_theRestAreBannedCitingTheLink() = runTest {
        seed()
        val bans = (0 until MAX_WIRE_ID_LIST + 3).map {
            row(
                AccountId("banned-$it"),
                RoomMemberRole.MEMBER,
                RoomMemberStatus.BANNED
            )
        }
        seedAccounts(bans.map { it.accountId })
        controlRows = controlRows + bans
        commitControl()

        service.createRoom(spaceId, "new", RoomType.TEXT_CHANNEL, everyone)

        assertEquals(MAX_WIRE_ID_LIST, assertIs<RoomCreatedDraft>(writes.first().detail).bans.size)
        val link = writes.single { it.kind == RoomWriteKind.SPACE_ROOM_LINK }
        val late = writes.filter { it.kind == RoomWriteKind.MEMBER_BAN }
        assertEquals(4, late.size)
        assertTrue(late.all { it.cause == link.id })
    }

    @Test
    fun createRoom_nonOwnerAdmin_leavesRoomAdminsAndInvitesToTheOwner() = runTest {
        seed(localRole = RoomMemberRole.ADMIN)

        service.createRoom(spaceId, "new", RoomType.TEXT_CHANNEL, everyone)

        assertEquals(
            listOf(RoomWriteKind.ROOM_CREATED, RoomWriteKind.SPACE_ROOM_ACCESS, RoomWriteKind.SPACE_ROOM_LINK),
            kinds(),
        )
        assertEquals(spaceOwner, assertIs<RoomCreatedDraft>(writes.first().detail).owner)
        assertTrue(spaceOwner in assertIs<RoomCreatedDraft>(writes.first().detail).memberAccountIds)
    }

    // --- policy --------------------------------------------------------------------------------------------

    private suspend fun defaultRole(): RoleId = SpaceIds.defaultRoleId(crypto, spaceId)
    private val customRole = RoleId(Uuid.parse("6f1c2a3e-0000-4000-8000-0000000000d1"))
    private val unknownRole = RoleId(Uuid.parse("6f1c2a3e-0000-4000-8000-0000000000d2"))

    /** The seeded catalog with [customRole] live and held by [holders]. */
    private suspend fun withCustomRole(vararg holders: AccountId) =
        updateCatalog { it.copy(roles = listOf(customRole), assignments = holders.associateWith { setOf(customRole) }) }

    @Test
    fun setRoleAccess_defaultRole_writesControlThenReconciles() = runTest {
        seed()

        val outcome = service.setRoleAccess(spaceId, chat, defaultRole(), setOf(AccessBit.READ))

        assertEquals(Outcome.Published, outcome)
        assertEquals(listOf(RoomWriteKind.SPACE_ROOM_ACCESS), kinds())
        assertEquals(spaceId.roomId, writes[0].roomId)
        assertEquals(Triple(chat, defaultRole(), setOf(AccessBit.READ)), writes[0].detail)
        assertEquals(listOf(RoomWrite::class, Reconciled::class), journal.map { it::class })
    }

    @Test
    fun setRoleAccess_customRole_writesTheRolesEntry() = runTest {
        seed()
        withCustomRole()

        assertEquals(Outcome.Published, service.setRoleAccess(spaceId, staff, customRole, everyone))

        assertEquals(Triple(staff, customRole, everyone), writes.single().detail)
        assertEquals(Reconciled(spaceId), journal.last())
    }

    // --- custom roles --------------------------------------------------------------------------------------

    @Test
    fun createRole_admin_writesRoleCreatedWithTheFieldsAndReturnsItsId() = runTest {
        seed()

        val result = service.createRole(spaceId, mapOf("name" to "Staff", "colour" to "#FF0000"))

        val created = assertIs<CreateResult.Created<RoleId>>(result)
        assertEquals(RoomWriteKind.ROLE_CREATED, writes.single().kind)
        assertEquals(
            created.value to listOf(MetadataEntry("name", "Staff"), MetadataEntry("colour", "#FF0000")),
            writes.single().detail,
        )
        assertEquals(spaceId.roomId, writes.single().roomId)
        assertEquals(
            1,
            reconciles.size,
            "one idempotent pass follows the write; a new role holds no bits, so it finds nothing"
        )
    }

    @Test
    fun createRole_twice_mintsDistinctIds() = runTest {
        seed()

        val first = assertIs<CreateResult.Created<RoleId>>(service.createRole(spaceId, mapOf("name" to "A")))
        val second = assertIs<CreateResult.Created<RoleId>>(service.createRole(spaceId, mapOf("name" to "B")))

        assertNotEquals(first.value, second.value)
    }

    @Test
    fun setRoleMetadata_customAndDefaultRole_isWrittenAsGiven() = runTest {
        seed()
        withCustomRole()

        assertEquals(
            Outcome.Published,
            service.setRoleMetadata(spaceId, customRole, mapOf("hoist" to "true"))
        )
        assertEquals(
            Outcome.Published,
            service.setRoleMetadata(spaceId, defaultRole(), mapOf("name" to "Everyone"))
        )

        assertEquals(listOf(RoomWriteKind.ROLE_METADATA, RoomWriteKind.ROLE_METADATA), kinds())
        assertEquals(customRole to listOf(MetadataEntry("hoist", "true")), writes[0].detail)
        assertEquals(defaultRole() to listOf(MetadataEntry("name", "Everyone")), writes[1].detail)
    }

    @Test
    fun assignRole_activeMember_writesControlThenReconciles() = runTest {
        seed()
        withCustomRole()

        val outcome = service.assignRole(spaceId, member, customRole)

        assertEquals(Outcome.Published, outcome)
        assertEquals(listOf(RoomWriteKind.ROLE_ASSIGN), kinds())
        assertEquals(member, writes[0].target)
        assertEquals(customRole, writes[0].detail)
        assertEquals(listOf(RoomWrite::class, Reconciled::class), journal.map { it::class })
    }

    @Test
    fun unassignRole_holder_writesControlThenReconciles() = runTest {
        seed()
        withCustomRole(member)

        val outcome = service.unassignRole(spaceId, member, customRole)

        assertEquals(Outcome.Published, outcome)
        assertEquals(listOf(RoomWriteKind.ROLE_UNASSIGN), kinds())
        assertEquals(member, writes[0].target)
        assertEquals(customRole, writes[0].detail)
        assertEquals(Reconciled(spaceId), journal.last())
    }

    @Test
    fun deleteRole_customRole_writesControlThenReconciles() = runTest {
        seed()
        withCustomRole(member)

        val outcome = service.deleteRole(spaceId, customRole)

        assertEquals(Outcome.Published, outcome)
        assertEquals(listOf(RoomWriteKind.ROLE_DELETED), kinds())
        assertEquals(customRole, writes[0].detail)
        assertEquals(listOf(RoomWrite::class, Reconciled::class), journal.map { it::class })
    }

    @Test
    fun start_withCustomRoles_listsTheDefaultRoleFirstWithMetadataPerRoomBitsAndHolders() =
        runTest(UnconfinedTestDispatcher()) {
            seed(localRole = RoomMemberRole.MEMBER)
            withCustomRole(member)
            updateCatalog { it.copy(access = it.access + ((staff to customRole) to setOf(AccessBit.READ))) }
            metadata.replace(
                MetadataSubject.Role(customRole), spaceId.roomId, listOf(MetadataEntry("name", "Staff")), emptyList(),
            )

            val details = started().single()

            assertEquals(listOf(defaultRole(), customRole), details.roles.map { it.roleId })
            val default = details.roles[0]
            assertEquals(mapOf(chat to everyone, staff to emptySet()), default.roomBits)
            val custom = details.roles[1]
            assertEquals(mapOf("name" to "Staff"), custom.metadata)
            assertEquals(mapOf(chat to emptySet(), staff to setOf(AccessBit.READ)), custom.roomBits)
            assertEquals(setOf(customRole), details.members.single { it.accountId == member }.roles)
            assertEquals(emptySet(), details.members.single { it.accountId == admin }.roles)
        }

    @Test
    fun start_spaceWithPictures_listsThemByMediaKeyFromTheControlRoomScope() =
        runTest(UnconfinedTestDispatcher()) {
            seed()
            val subject = MetadataSubject.Space(spaceId)
            val ref = MediaRef(fileIdOfName("icon.png"), "image/png", 120L, MediaSize(8, 6))
            metadata.replace(
                subject, spaceId.roomId, emptyList(),
                listOf(StoredMediaRef(subject, spaceId.roomId, SpaceMediaKeys.ICON, ref)),
            )
            metadata.replace(
                subject, RoomId(Uuid.parse("6f1c2a3e-0000-4000-8000-0000000000e0")), emptyList(),
                listOf(
                    StoredMediaRef(
                        subject,
                        RoomId(Uuid.parse("6f1c2a3e-0000-4000-8000-0000000000e0")),
                        SpaceMediaKeys.BANNER,
                        ref
                    )
                ),
            )

            val details = started().single()

            assertEquals(setOf(SpaceMediaKeys.ICON), details.media.keys)
            assertEquals(fileIdOfName("icon.png"), details.media.getValue(SpaceMediaKeys.ICON).fileId)
        }

    @Test
    fun setRoomArchived_writesTheIntentThenArchivesTheRoom() = runTest {
        seed()
        foldControlWrites()

        service.setRoomArchived(spaceId, chat, archived = true)

        assertEquals(listOf(RoomWriteKind.SPACE_ROOM_SETTING), kinds())
        assertEquals(chat to RoomSettingEntries.archived(true), writes[0].detail)
        assertEquals(Reconciled(spaceId), journal.last())
    }

    @Test
    fun setJoinPolicy_open_writesControlThenReconciles() = runTest {
        seed()
        foldControlWrites()

        service.setJoinPolicy(spaceId, JoinPolicy.OPEN)

        assertEquals(listOf(RoomWriteKind.SETTING), kinds())
        assertEquals(RoomSettingEntries.joinPolicy(JoinPolicy.OPEN), writes[0].detail)
        assertEquals(spaceId.roomId, writes[0].roomId)
        assertEquals(Reconciled(spaceId), journal.last())
    }

    @Test
    fun archiveSpace_owner_archivesTheControlRoomThenReconciles() = runTest {
        seed()
        foldControlWrites()

        assertEquals(Outcome.Published, service.archiveSpace(spaceId))

        assertEquals(listOf(spaceId.roomId), writes.map { it.roomId })
        assertEquals(RoomSettingEntries.archived(true), writes[0].detail)
        assertEquals(Reconciled(spaceId), journal.last())
    }

    @Test
    fun start_otherScopeWritesSameRoomAndRoleIds_detailsReadOnlyTheSpacesOwnRows() =
        runTest(UnconfinedTestDispatcher()) {
            seed(localRole = RoomMemberRole.MEMBER)
            withCustomRole(member)
            val otherControl = RoomId(Uuid.parse("6f1c2a3e-0000-4000-8000-0000000000d0"))
            metadata.replace(
                MetadataSubject.Room(chat), spaceId.roomId, listOf(MetadataEntry("name", "Own chat")), emptyList(),
            )
            metadata.replace(
                MetadataSubject.Room(chat), otherControl, listOf(MetadataEntry("name", "Hijacked")), emptyList(),
            )
            metadata.replace(
                MetadataSubject.Role(customRole), spaceId.roomId, listOf(MetadataEntry("name", "Staff")), emptyList(),
            )
            metadata.replace(
                MetadataSubject.Role(customRole), otherControl, listOf(MetadataEntry("name", "Hijacked")), emptyList(),
            )

            val details = started().single()

            assertEquals(mapOf("name" to "Own chat"), details.rooms.single { it.roomId == chat }.metadata)
            assertEquals(mapOf("name" to "Staff"), details.roles.single { it.roleId == customRole }.metadata)
        }

    @Test
    fun setSpaceMetadata_diff_isWrittenAsGiven() = runTest {
        seed()

        val outcome = service.setSpaceMetadata(spaceId, mapOf("name" to "Renamed", "topic" to null))

        assertEquals(Outcome.Published, outcome)
        assertEquals(
            listOf(MetadataEntry("name", "Renamed"), MetadataEntry("topic", null)),
            writes.single().detail,
        )
    }

    private fun picture(name: String, mimeType: String? = "image/png", size: Long? = 10L): ProfileImageChange.Replace {
        if (size != null) sourceSizes[name] = size
        return ProfileImageChange.Replace(
            PickedFile(
                name,
                mimeType,
                FileSource.LocalPath(Path("/pics/$name")),
                keepCopy = true,
                mediaSize = MediaSize(8, 6)
            ),
        )
    }

    @Test
    fun setSpaceMedia_replace_publishesTheImportedPictureUnderItsKey() = runTest {
        seed()

        val outcome = service.setSpaceMedia(spaceId, mapOf(SpaceMediaKeys.ICON to picture("icon.png")))

        assertEquals(Outcome.Published, outcome)
        val entry = world.roomEvents.spaceMedia.single().single()
        assertEquals(SpaceMediaKeys.ICON, entry.key)
        assertEquals(fileIdOfName("icon.png"), entry.ref?.fileId)
        assertEquals(attachments.confirmed.map { it.fileId }, listOf(fileIdOfName("icon.png")))
        assertTrue(attachments.released.isEmpty())
    }

    @Test
    fun setSpaceMedia_remove_publishesANullRef() = runTest {
        seed()

        val outcome = service.setSpaceMedia(spaceId, mapOf(SpaceMediaKeys.BANNER to ProfileImageChange.Remove))

        assertEquals(Outcome.Published, outcome)
        assertEquals(listOf(MediaEntry(SpaceMediaKeys.BANNER, null)), world.roomEvents.spaceMedia.single())
    }

    @Test
    fun setSpaceMedia_keepOnly_writesNothingNew() = runTest {
        seed()

        service.setSpaceMedia(spaceId, mapOf(SpaceMediaKeys.ICON to ProfileImageChange.Keep))

        assertTrue(world.roomEvents.spaceMedia.single().isEmpty())
    }

    @Test
    fun setSpaceMedia_unknownWellFormedKey_isPublished() = runTest {
        seed()

        val outcome = service.setSpaceMedia(spaceId, mapOf("poster" to picture("poster.png")))

        assertEquals(Outcome.Published, outcome)
        assertEquals("poster", world.roomEvents.spaceMedia.single().single().key)
    }

    @Test
    fun setSpaceMedia_pictureOverTheLimit_isRefusedImageTooLarge() = runTest {
        seed()

        val outcome = service.setSpaceMedia(spaceId, mapOf(SpaceMediaKeys.ICON to picture("big.png", size = 5000L)))

        assertRefused(SpaceEventRefusal.Image(ImageRefusal.TooLarge), outcome, "setSpaceMedia")
        assertTrue(writes.isEmpty())
    }

    @Test
    fun setSpaceMedia_nonImage_isRefusedImageUnreadable() = runTest {
        seed()

        val outcome = service.setSpaceMedia(spaceId, mapOf(SpaceMediaKeys.ICON to picture("a.txt", "text/plain")))

        assertRefused(SpaceEventRefusal.Image(ImageRefusal.Unreadable), outcome, "setSpaceMedia")
    }

    @Test
    fun setSpaceMedia_publishFails_releasesThePinnedPicture() = runTest {
        seed()
        world.roomEvents.onPublish = { throw DagException.FrontierUnavailable(it.roomId) }

        val outcome = service.setSpaceMedia(spaceId, mapOf(SpaceMediaKeys.ICON to picture("icon.png")))

        assertRefused(SpaceEventRefusal.HistoryIncomplete, outcome, "setSpaceMedia")
        assertEquals(1, attachments.released.size)
        assertTrue(attachments.confirmed.isEmpty())
    }

    @Test
    fun setRoomMetadata_linkedRoom_isWrittenToTheControlRoom() = runTest {
        seed()

        service.setRoomMetadata(spaceId, chat, mapOf("category" to "General"))

        assertEquals(RoomWriteKind.SPACE_ROOM_METADATA, writes.single().kind)
        assertEquals(chat to listOf(MetadataEntry("category", "General")), writes.single().detail)
    }

    // --- invitations and offers ----------------------------------------------------------------------------

    @Test
    fun invite_outsider_writesControlInviteThenReconcilesThenSendsTheOffer() = runTest {
        seed()

        val outcome = service.invite(spaceId, outsider)

        assertEquals(Outcome.Published, outcome)
        assertEquals(listOf(RoomWriteKind.MEMBER_INVITE), kinds())
        assertEquals(spaceId.roomId, writes[0].roomId)
        assertEquals(
            listOf(RoomWrite::class, Reconciled::class, SentOffer::class, Reconciled::class),
            journal.map { it::class },
        )
    }

    @Test
    fun invite_alreadyInvited_onlySendsTheOfferAgain() = runTest {
        seed()

        val outcome = service.invite(spaceId, invited)

        assertEquals(Outcome.Published, outcome)
        assertEquals(emptyList(), kinds())
        assertEquals(listOf(SentOffer::class, Reconciled::class), journal.map { it::class })
        assertEquals(invited, offers.single().target)
    }

    @Test
    fun invite_outsider_offerCarriesTheInviteParentsAndTheAdminsAsCandidates() = runTest {
        seed()
        reconciler.onReconcile = { world.roomEvents.publishMemberInvite(chat, outsider, writes.last().id) }

        service.invite(spaceId, outsider)

        val sent = offers.single()
        assertEquals(outsider, sent.target)
        assertEquals(spaceId, sent.offer.spaceId)
        assertEquals(world.frontier(spaceId.roomId), sent.offer.controlParents)
        assertEquals(writes[0].id, sent.offer.controlParents.single())
        val roomParents = sent.offer.roomParents.single()
        assertEquals(chat, roomParents.roomId)
        assertEquals(listOf(writes[1].id), roomParents.parents)
        assertEquals(listOf(local, admin), sent.offer.candidates)
        assertEquals("Space", sent.offer.nameHint)
    }

    @Test
    fun invite_localIsAdmin_candidatesAreTheInviterTheOwnerAndTheAdmins() = runTest {
        seed(localRole = RoomMemberRole.ADMIN)

        service.invite(spaceId, outsider)

        assertEquals(setOf(local, spaceOwner, admin), offers.single().offer.candidates.toSet())
        assertEquals(local, offers.single().offer.candidates.first())
    }

    @Test
    fun shareOffer_closedSpace_isRefusedSpaceClosed() = runTest {
        seed(localRole = RoomMemberRole.MEMBER)

        assertRefused(SpaceEventRefusal.SpaceClosed, service.shareOffer(spaceId, outsider), "shareOffer")
    }

    @Test
    fun shareOffer_openSpace_anyMemberSendsTheCurrentFrontiersWithoutWriting() = runTest {
        seed(localRole = RoomMemberRole.MEMBER, joinPolicy = JoinPolicy.OPEN)

        val outcome = service.shareOffer(spaceId, outsider)

        assertEquals(Outcome.Published, outcome)
        assertTrue(writes.isEmpty())
        val offer = offers.single().offer
        assertEquals(world.frontier(spaceId.roomId), offer.controlParents)
        assertEquals(world.frontier(chat), offer.roomParents.single().parents)
    }

    private suspend fun storeOffer(
        inviter: AccountId = admin,
        controlParents: List<MessageId> = listOf(MessageId(Uuid.random())),
    ): StoredSpaceOffer {
        val roomParents = listOf(MessageId(Uuid.random()))
        inbox.start(offerScope)
        inbox.receive(
            SpaceOfferPayload.Offer(
                spaceId = spaceId,
                controlParents = controlParents,
                roomParents = listOf(SpaceOfferPayload.RoomParents(chat, roomParents)),
                candidates = listOf(inviter, local),
                nameHint = "Club",
            ),
            inviter,
        )
        return StoredSpaceOffer(
            spaceId = spaceId,
            inviter = inviter,
            controlParents = controlParents,
            roomParents = mapOf(chat to roomParents),
            candidates = listOf(inviter, local),
            nameHint = "Club",
            receivedAt = epochStart,
        )
    }

    @Test
    fun acceptOffer_storedOffer_joinsTheControlRoomOnTheOffersParentsAndTheSharedCandidates() = runTest {
        seed(localRole = RoomMemberRole.MEMBER, localStatus = RoomMemberStatus.INVITED)
        val offer = storeOffer()

        val outcome = service.acceptOffer(spaceId, admin)

        assertEquals(Outcome.Published, outcome)
        val join = writes.single()
        assertEquals(RoomWriteKind.MEMBER_JOIN, join.kind)
        assertEquals(spaceId.roomId, join.roomId)
        assertEquals(offer.controlParents to setOf(admin, spaceOwner, member), join.detail)
    }

    @Test
    fun acceptOffer_joinFoldedAndIgnoredWithOnlyOwnNodesOnTheFrontier_joinsNothingAgain() = runTest {
        seed(localRole = RoomMemberRole.MEMBER, localStatus = RoomMemberStatus.INVITED)
        storeOffer()
        service.acceptOffer(spaceId, admin)
        messages.updateOrphanedFlag(writes.single().id, false)

        service.acceptOffer(spaceId, admin)

        assertEquals(1, writes.count { it.kind == RoomWriteKind.MEMBER_JOIN })
    }

    @Test
    fun acceptOffer_ignoredJoinAndASinceArrivedForeignNode_joinsAgain() = runTest {
        seed(localRole = RoomMemberRole.MEMBER, localStatus = RoomMemberStatus.INVITED)
        storeOffer()
        service.acceptOffer(spaceId, admin)
        val join = writes.single()
        messages.updateOrphanedFlag(join.id, false)
        world.event(spaceId.roomId, admin, RoomEventPayload.MemberInvite(local, null), prevIds = listOf(join.id))

        service.acceptOffer(spaceId, admin)

        assertEquals(2, writes.count { it.kind == RoomWriteKind.MEMBER_JOIN })
    }

    @Test
    fun acceptOffer_joinAlreadyOutstanding_joinsNothingTwice() = runTest {
        seed(localRole = RoomMemberRole.MEMBER, localStatus = RoomMemberStatus.INVITED)
        storeOffer()
        service.acceptOffer(spaceId, admin)

        val outcome = service.acceptOffer(spaceId, admin)

        assertEquals(Outcome.Published, outcome)
        assertEquals(1, writes.count { it.kind == RoomWriteKind.MEMBER_JOIN })
    }

    @Test
    fun acceptOffer_noStoredOffer_isRefusedOfferNotFound() = runTest {
        seed(localRole = RoomMemberRole.MEMBER, localStatus = RoomMemberStatus.INVITED)

        assertRefused(SpaceEventRefusal.OfferNotFound, service.acceptOffer(spaceId, admin), "acceptOffer")
    }

    @Test
    fun acceptOffer_offerWithoutParents_isRefusedOfferNotFound() = runTest {
        seed(localRole = RoomMemberRole.MEMBER, localStatus = RoomMemberStatus.INVITED)
        storeOffer(controlParents = emptyList())

        assertRefused(SpaceEventRefusal.OfferNotFound, service.acceptOffer(spaceId, admin), "acceptOffer")
    }

    @Test
    fun acceptOffer_localBanned_isRefusedBanned() = runTest {
        seed(localRole = RoomMemberRole.MEMBER, localStatus = RoomMemberStatus.BANNED)
        storeOffer()

        assertRefused(SpaceEventRefusal.Banned, service.acceptOffer(spaceId, admin), "acceptOffer")
    }

    @Test
    fun acceptOffer_globalSpaceId_isRefusedSpaceNotFound() = runTest {
        seed(localRole = RoomMemberRole.MEMBER, localStatus = RoomMemberStatus.INVITED)

        val outcome = service.acceptOffer(SpaceId(RoomId.GLOBAL), admin)

        assertRefused(SpaceEventRefusal.SpaceNotFound, outcome, "acceptOffer")
        assertTrue(writes.isEmpty())
    }

    @Test
    fun acceptOffer_offerCandidatesAndControlMembers_joinsPushedToTheSharedCandidateSet() = runTest {
        seed(localRole = RoomMemberRole.MEMBER, localStatus = RoomMemberStatus.INVITED)
        val outsider = AccountId("outsider")
        val parents = listOf(MessageId(Uuid.random()))
        spaceRepository.upsertOffer(
            StoredSpaceOffer(spaceId, outsider, parents, emptyMap(), listOf(outsider, local), "Club", epochStart),
        )

        service.acceptOffer(spaceId, outsider)

        val (sentParents, candidates) = writes.single().detail as Pair<*, *>
        assertEquals(parents, sentParents)
        assertTrue(candidates is Set<*> && outsider in candidates && admin in candidates && local !in candidates)
    }

    @Test
    fun acceptOffer_alreadyActive_writesNothing() = runTest {
        seed(localRole = RoomMemberRole.MEMBER)
        // Stored straight into the repository: the inbox itself no longer keeps an offer for a joined space.
        spaceRepository.upsertOffer(
            StoredSpaceOffer(
                spaceId = spaceId,
                inviter = admin,
                controlParents = listOf(MessageId(Uuid.random())),
                roomParents = emptyMap(),
                candidates = listOf(admin, local),
                nameHint = "Club",
                receivedAt = epochStart,
            ),
        )

        assertEquals(Outcome.Published, service.acceptOffer(spaceId, admin))
        assertTrue(writes.isEmpty())
    }

    @Test
    fun dismissOffer_removesItFromTheOfferList() = runTest(UnconfinedTestDispatcher()) {
        seed(localRole = RoomMemberRole.MEMBER, localStatus = RoomMemberStatus.INVITED)
        storeOffer()
        service.start(backgroundScope)
        runCurrent()
        assertEquals(listOf(SpaceOfferView(spaceId, admin, "Club", epochStart, joining = false)), service.offers.value)

        service.dismissOffer(spaceId, admin)
        runCurrent()

        assertTrue(service.offers.value.isEmpty())
        assertNull(spaceRepository.offer(spaceId, admin))
    }

    // --- membership ----------------------------------------------------------------------------------------

    @Test
    fun leave_owner_handsTheSpaceOverInTheControlRoomThenEveryOwnedRoomThenReconciles() = runTest {
        seed()

        val outcome = service.leave(spaceId, admin)

        assertEquals(Outcome.Published, outcome)
        assertEquals(List(3) { RoomWriteKind.MEMBER_REMOVE }, kinds())
        val control = writes.first()
        assertEquals(spaceId.roomId, control.roomId)
        assertEquals(local, control.target)
        assertEquals(admin, control.detail)
        val roomHandovers = writes.drop(1)
        assertEquals(setOf(chat, staff), roomHandovers.map { it.roomId }.toSet())
        assertTrue(roomHandovers.all { it.target == local && it.detail == admin && it.cause == control.id })
        assertEquals(Reconciled(spaceId), journal.last())
    }

    @Test
    fun leave_ownerWithTheSuccessorBannedInARoom_skipsThatRoomForTheReconciler() = runTest {
        seed()
        commitSpaceRoom(
            chat, "chat", RoomType.TEXT_CHANNEL, RoomSettings(emptySet(), JoinPolicy.CLOSED, false, null),
            listOf(row(local, RoomMemberRole.OWNER), row(admin, RoomMemberRole.MEMBER, RoomMemberStatus.BANNED)),
        )

        service.leave(spaceId, admin)

        assertEquals(setOf(spaceId.roomId, staff), writes.map { it.roomId }.toSet())
    }

    @Test
    fun handovers_ownerLeave_isPendingUntilEveryNodeIsAcknowledgedByAnotherAccount() = runTest {
        seed()
        service.start(backgroundScope)
        runCurrent()

        service.leave(spaceId, admin)
        assertEquals(setOf(spaceId), service.handovers.value)

        world.carrier.deliveries.emit(MessageAck(writes[0].id, local))
        world.carrier.deliveries.emit(MessageAck(writes[1].id, admin))
        world.carrier.deliveries.emit(MessageAck(writes[2].id, admin))
        runCurrent()
        assertEquals(
            setOf(spaceId),
            service.handovers.value,
            "the control node is still unacknowledged by another account"
        )

        world.carrier.deliveries.emit(MessageAck(writes[0].id, admin))
        runCurrent()
        assertTrue(service.handovers.value.isEmpty())
    }

    @Test
    fun handovers_memberLeave_isNeverPending() = runTest {
        seed(localRole = RoomMemberRole.MEMBER)

        service.leave(spaceId)

        assertTrue(service.handovers.value.isEmpty())
    }

    @Test
    fun leave_member_leavesControlThenReconciles() = runTest {
        seed(localRole = RoomMemberRole.MEMBER)

        service.leave(spaceId)

        assertEquals(listOf(spaceId.roomId), writes.map { it.roomId })
        assertNull(writes[0].detail)
        assertEquals(Reconciled(spaceId), journal.last())
    }

    @Test
    fun kick_member_removesFromControlThenReconciles() = runTest {
        seed()

        val outcome = service.kick(spaceId, member)

        assertEquals(Outcome.Published, outcome)
        assertEquals(listOf(RoomWrite::class, Reconciled::class), journal.map { it::class })
        assertEquals(RoomWriteKind.MEMBER_REMOVE, writes.single().kind)
        assertEquals(spaceId.roomId, writes.single().roomId)
        assertEquals(member, writes.single().target)
    }

    @Test
    fun ban_member_bansInControlThenReconciles() = runTest {
        seed()

        service.ban(spaceId, member)

        assertEquals(listOf(RoomWrite::class, Reconciled::class), journal.map { it::class })
        assertEquals(RoomWriteKind.MEMBER_BAN, writes.single().kind)
        assertEquals(spaceId.roomId, writes.single().roomId)
    }

    @Test
    fun unban_bannedAccount_unbansInControlThenReconciles() = runTest {
        seed()

        service.unban(spaceId, banned)

        assertEquals(listOf(RoomWrite::class, Reconciled::class), journal.map { it::class })
        assertEquals(RoomWriteKind.MEMBER_UNBAN, writes.single().kind)
        assertEquals(spaceId.roomId, writes.single().roomId)
    }

    @Test
    fun withdrawInvite_invitedAccount_removesFromControlThenReconciles() = runTest {
        seed()

        service.withdrawInvite(spaceId, invited)

        assertEquals(listOf(RoomWrite::class, Reconciled::class), journal.map { it::class })
        assertEquals(RoomWriteKind.MEMBER_REMOVE, writes.single().kind)
        assertEquals(invited, writes.single().target)
    }

    @Test
    fun grantAdmin_member_promotesInControlThenReconciles() = runTest {
        seed()

        service.grantAdmin(spaceId, member)

        assertEquals(listOf(RoomWrite::class, Reconciled::class), journal.map { it::class })
        assertEquals(RoomWriteKind.ADD_ADMIN, writes.single().kind)
        assertEquals(spaceId.roomId, writes.single().roomId)
    }

    @Test
    fun revokeAdmin_admin_demotesInControlThenReconciles() = runTest {
        seed()

        service.revokeAdmin(spaceId, admin)

        assertEquals(listOf(RoomWrite::class, Reconciled::class), journal.map { it::class })
        assertEquals(RoomWriteKind.REMOVE_ADMIN, writes.single().kind)
        assertEquals(spaceId.roomId, writes.single().roomId)
    }

    private fun TestScope.started(): List<SpaceDetails> {
        service.start(backgroundScope)
        runCurrent()
        return service.spaces.value
    }

    // --- reads ---------------------------------------------------------------------------------------------

    @Test
    fun start_localMember_listsMembersAndTheLinkedRoomsItIsActiveIn() = runTest(UnconfinedTestDispatcher()) {
        seed(localRole = RoomMemberRole.MEMBER)
        metadata.replace(
            MetadataSubject.Space(spaceId),
            spaceId.roomId,
            listOf(MetadataEntry("name", "Club")),
            emptyList()
        )

        val details = started().single()

        assertEquals("Club", details.name)
        assertEquals(RoomMemberRole.MEMBER, details.localRole)
        assertEquals(JoinPolicy.CLOSED, details.joinPolicy)
        assertEquals(SpaceIds.defaultRoleId(crypto, spaceId), details.defaultRoleId)
        assertEquals(
            setOf(local, spaceOwner, admin, member, invited, banned),
            details.members.map { it.accountId }.toSet()
        )
        val room = details.rooms.single()
        assertEquals(chat, room.roomId)
        assertEquals(everyone, details.roles.single { it.roleId == details.defaultRoleId }.roomBits[chat])
    }

    @Test
    fun start_brokenLink_isNotListed() = runTest(UnconfinedTestDispatcher()) {
        seed(localRole = RoomMemberRole.ADMIN)
        // The catalog types the room differently from its genesis: a broken link.
        updateCatalog { it.copy(links = it.links + (chat to RoomType.VOICE_CHANNEL)) }

        assertEquals(listOf(staff), started().single().rooms.map { it.roomId })
    }

    @Test
    fun start_roomMetadataName_isInTheRoomsMetadata() = runTest(UnconfinedTestDispatcher()) {
        seed()
        metadata.replace(
            MetadataSubject.Room(chat),
            spaceId.roomId,
            listOf(MetadataEntry("name", "lobby")),
            emptyList()
        )

        assertEquals("lobby", started().single().rooms.first { it.roomId == chat }.metadata["name"])
    }

    @Test
    fun start_listsTheSpacesTheLocalAccountIsActiveIn() = runTest(UnconfinedTestDispatcher()) {
        seed(localRole = RoomMemberRole.ADMIN)

        service.start(backgroundScope)
        runCurrent()

        assertEquals(
            listOf("Space" to RoomMemberRole.ADMIN),
            service.spaces.value.map { it.name to it.localRole },
        )
    }

    @Test
    fun start_localInvitedOnly_listsNoSpace() = runTest(UnconfinedTestDispatcher()) {
        seed(localRole = RoomMemberRole.MEMBER, localStatus = RoomMemberStatus.INVITED)

        service.start(backgroundScope)
        runCurrent()

        assertTrue(service.spaces.value.isEmpty())
    }

    private companion object {
        val epochStart = Instant.fromEpochSeconds(1_000_000L)
    }
}
