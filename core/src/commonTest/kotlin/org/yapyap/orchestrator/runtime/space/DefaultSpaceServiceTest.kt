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
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.dag.RoomCreatedDraft
import org.yapyap.orchestrator.dag.SpaceIds
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.metadata.MetadataSubject
import org.yapyap.orchestrator.space.DefaultSpaceOfferInbox
import org.yapyap.orchestrator.space.RoomSettingEntries
import org.yapyap.orchestrator.space.SpaceDesiredState
import org.yapyap.orchestrator.space.SpaceViewReader
import org.yapyap.orchestrator.store.Room
import org.yapyap.orchestrator.store.RoomMember
import org.yapyap.orchestrator.store.RoomSettings
import org.yapyap.routing.router.MessageAck
import org.yapyap.orchestrator.store.SpaceCatalog
import org.yapyap.orchestrator.store.StoredSpaceOffer
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.JoinPolicy
import org.yapyap.protocol.MAX_ROOM_CREATED_MEMBERS
import org.yapyap.protocol.MAX_WIRE_ID_LIST
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoleId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.MetadataEntry
import org.yapyap.protocol.envelopes.RoomEventPayload
import org.yapyap.protocol.envelopes.SettingEntry
import org.yapyap.protocol.envelopes.SpaceOfferPayload
import org.yapyap.protocol.identity.AccountIdentity
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.FakeLocalIdentity
import org.yapyap.testfixtures.FakeMessageRepository
import org.yapyap.testfixtures.FakeMetadataRepository
import org.yapyap.testfixtures.FakeRoomRepository
import org.yapyap.testfixtures.FakeSpaceRepository
import org.yapyap.testfixtures.InMemoryIdentityStore
import org.yapyap.testfixtures.RecordingSyncCoordinator
import org.yapyap.testfixtures.SyncRequest
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.orchestrator.file.FileSource
import org.yapyap.orchestrator.file.ProfileImageImporter
import org.yapyap.orchestrator.file.io.FileAccess
import org.yapyap.orchestrator.runtime.account.ProfileImageChange
import org.yapyap.orchestrator.runtime.message.MediaSize
import org.yapyap.orchestrator.runtime.message.PickedFile
import org.yapyap.orchestrator.metadata.StoredMediaRef
import org.yapyap.protocol.envelopes.MediaEntry
import org.yapyap.protocol.envelopes.MediaRef
import org.yapyap.testfixtures.RecordingOutgoingAttachments
import org.yapyap.testfixtures.fileIdOfName
import org.yapyap.testfixtures.testFileAccess
import kotlinx.io.files.Path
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
 * The space service against fake stores and a recording projector: refusals write nothing, and every action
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

    private val crypto = DefaultCryptoProvider()
    private val messages = FakeMessageRepository()
    private val rooms = FakeRoomRepository()
    private val spaceRepository = FakeSpaceRepository()
    private val metadata = FakeMetadataRepository()
    private val identities = InMemoryIdentityStore()
    private val journal = mutableListOf<Any>()
    private val projector = RecordingSpaceProjector(messages, local, journal)
    private val sync = RecordingSyncCoordinator()
    private val config = MutableStateFlow(OrchestratorConfig())
    private val inbox = DefaultSpaceOfferInbox(
        spaceRepository,
        rooms,
        identities,
        FakeLocalIdentity(local),
        config,
        FakeClock(epochStart)
    )
    private val reconciler = RecordingSpaceReconciler(journal)
    private val offerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @AfterTest
    fun stopOfferInbox() = offerScope.cancel()

    private val carrier = RecordingOfferCarrier(journal)

    private val attachments = RecordingOutgoingAttachments()

    /** Sizes of the pickable sources; a path absent here is unreadable. */
    private val sourceSizes = mutableMapOf<String, Long>()
    private val fileAccess = object : FileAccess by testFileAccess() {
        override suspend fun size(source: FileSource): Long? = sourceSizes[(source as FileSource.LocalPath).path.name]
    }

    private val service = DefaultSpaceService(
        projector = projector,
        syncCoordinator = sync,
        views = SpaceViewReader(rooms, spaceRepository, crypto),
        roomRepository = rooms,
        messageRepository = messages,
        spaceRepository = spaceRepository,
        metadata = metadata,
        offerInbox = inbox,
        messageCarrier = carrier,
        identityReader = identities,
        localIdentity = FakeLocalIdentity(local),
        orchestratorConfig = config,
        spaceReconciler = reconciler,
        imageImporter = ProfileImageImporter(attachments, fileAccess, MutableStateFlow(1000L)),
    )

    private val writes get() = projector.writes
    private fun kinds(): List<Write> = writes.map { it.kind }
    private val offers get() = journal.filterIsInstance<SentOffer>()
    private val reconciles get() = journal.filterIsInstance<Reconciled>()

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
        for (account in listOf(local, spaceOwner, admin, member, invited, banned, outsider)) {
            identities.accounts[account.id] = AccountIdentity(account, account.id)
            identities.identityStatuses[account.id] = IdentityStatus.ACTIVE
        }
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
        commitControl()
        val defaultRole = SpaceIds.defaultRoleId(crypto, spaceId)
        spaceRepository.catalogs[spaceId] = SpaceCatalog(
            links = mapOf(chat to RoomType.TEXT_CHANNEL, staff to RoomType.VOICE_CHANNEL),
            access = mapOf((chat to defaultRole) to everyone),
            archivedRooms = emptySet(),
            formerOwners = emptySet(),
            roles = emptyList(),
            assignments = emptyMap(),
        )
        val roomSettings = RoomSettings(setOf(AccessBit.WRITE, AccessBit.REACT), JoinPolicy.CLOSED, false, null)
        val chatMembers =
            listOf(row(owner, RoomMemberRole.OWNER)) + (if (local == owner) emptyList() else listOf(localRow)) +
                    listOf(
                        row(admin, RoomMemberRole.ADMIN),
                        row(member, RoomMemberRole.MEMBER),
                        row(invited, RoomMemberRole.MEMBER, RoomMemberStatus.INVITED)
                    )
        rooms.commitFold(chat, "chat", RoomType.TEXT_CHANNEL, spaceId, roomSettings, chatMembers, emptyMap())
        val staffMembers = listOf(row(owner, RoomMemberRole.OWNER), row(admin, RoomMemberRole.ADMIN)) +
                (if (local != owner && localRole == RoomMemberRole.ADMIN) listOf(localRow) else emptyList())
        rooms.commitFold(
            staff,
            "staff",
            RoomType.VOICE_CHANNEL,
            spaceId,
            roomSettings.copy(defaultBits = emptySet()),
            staffMembers,
            emptyMap(),
        )
        for (id in listOf(spaceId.roomId, chat, staff)) projector.append(id)
    }

    private suspend fun commitControl() = rooms.commitFold(
        spaceId.roomId, "Space", RoomType.SPACE_CONTROL, null, controlSettings, controlRows, emptyMap(),
    )

    /**
     * Commits what the control room's fold would after each control write, as far as the tests below read it:
     * the default role's access, a room's archive intent, and the space's join policy and archive.
     */
    private fun foldControlWrites() {
        projector.afterWrite = { written ->
            when (written.kind) {
                Write.SPACE_ROOM_ACCESS -> {
                    val (room, role, bits) = written.detail as Triple<*, *, *>
                    val catalog = spaceRepository.catalogOf(spaceId)
                    spaceRepository.catalogs[spaceId] = catalog.copy(
                        access = catalog.access + ((room as RoomId to role as RoleId) to (bits as Set<*>).filterIsInstance<AccessBit>()
                            .toSet()),
                    )
                }

                Write.SPACE_ROOM_SETTING -> {
                    val (room, setting) = written.detail as Pair<*, *>
                    val catalog = spaceRepository.catalogOf(spaceId)
                    val archived = (setting as SettingEntry).value != null
                    spaceRepository.catalogs[spaceId] = catalog.copy(
                        archivedRooms = if (archived) catalog.archivedRooms + (room as RoomId) else catalog.archivedRooms - (room as RoomId),
                    )
                }

                Write.SETTING -> if (written.roomId == spaceId.roomId) {
                    val setting = written.detail as SettingEntry
                    controlSettings = when (setting.key) {
                        "joinPolicy" -> controlSettings.copy(joinPolicy = if (setting.value == "open") JoinPolicy.OPEN else JoinPolicy.CLOSED)
                        else -> controlSettings.copy(archived = setting.value != null)
                    }
                    commitControl()
                }

                else -> Unit
            }
        }
    }

    private suspend fun frontier(roomId: RoomId): List<MessageId> =
        messages.findRoomFrontier(roomId).map { it.payload.messageId }

    private fun assertRefused(reason: SpaceEventRefusal, outcome: SpaceEventOutcome) {
        assertEquals(SpaceEventOutcome.Refused(reason), outcome)
        assertTrue(writes.isEmpty(), "a refusal writes nothing, wrote $writes")
        assertTrue(offers.isEmpty())
        assertTrue(reconciles.isEmpty(), "a refusal reconciles nothing")
    }

    // --- authority and lookup refusals ---------------------------------------------------------------------

    @Test
    fun kick_unknownSpace_isRefusedSpaceNotFound() = runTest {
        seed()

        assertRefused(SpaceEventRefusal.SpaceNotFound, service.kick(SpaceId(RoomId(Uuid.random())), member))
    }

    @Test
    fun kick_localNotInTheSpace_isRefusedNotMember() = runTest {
        seed(localRole = RoomMemberRole.MEMBER, localStatus = RoomMemberStatus.REMOVED)

        assertRefused(SpaceEventRefusal.NotMember, service.kick(spaceId, member))
    }

    @Test
    fun kick_localBanned_isRefusedBanned() = runTest {
        seed(localRole = RoomMemberRole.MEMBER, localStatus = RoomMemberStatus.BANNED)

        assertRefused(SpaceEventRefusal.Banned, service.kick(spaceId, member))
    }

    @Test
    fun kick_plainMember_isRefusedNotAdmin() = runTest {
        seed(localRole = RoomMemberRole.MEMBER)

        assertRefused(SpaceEventRefusal.NotAdmin, service.kick(spaceId, member))
    }

    @Test
    fun archiveSpace_admin_isRefusedNotOwner() = runTest {
        seed(localRole = RoomMemberRole.ADMIN)

        assertRefused(SpaceEventRefusal.NotOwner, service.archiveSpace(spaceId))
    }

    // --- creation ------------------------------------------------------------------------------------------

    @Test
    fun createSpace_blankName_isRefusedInvalidName() = runTest {
        val result = service.createSpace("   ")

        assertEquals(CreateResult.Refused(SpaceEventRefusal.InvalidName), result)
        assertTrue(writes.isEmpty())
    }

    @Test
    fun createSpace_unknownInvitee_isRefusedBeforeAnyWrite() = runTest {
        seed()

        val result = service.createSpace("Club", setOf(stranger))

        assertEquals(CreateResult.Refused(SpaceEventRefusal.UnknownAccount), result)
        assertTrue(writes.isEmpty())
    }

    @Test
    fun createSpace_withInvitee_createsThenInvitesThenSendsTheOffer() = runTest {
        seed()
        val fresh = SpaceId(RoomId(Uuid.random()))
        projector.createdSpaceId = fresh
        projector.onSpaceCreated = { id ->
            rooms.commitFold(
                id.roomId, "Club", RoomType.SPACE_CONTROL, null, RoomSettings.STANDALONE,
                listOf(row(local, RoomMemberRole.OWNER)), emptyMap(),
            )
        }

        val result = service.createSpace("  Club  ", setOf(outsider))

        assertEquals(CreateResult.Created(fresh), result)
        assertEquals(listOf(Write.SPACE_CREATED, Write.MEMBER_INVITE), kinds())
        assertEquals("Club", writes.first().detail)
        assertEquals(
            listOf(Written::class, Written::class, Reconciled::class, SentOffer::class),
            journal.map { it::class },
        )
        assertEquals(outsider, offers.single().target)
    }

    @Test
    fun createRoom_blankName_isRefusedInvalidName() = runTest {
        seed()

        assertEquals(
            CreateResult.Refused(SpaceEventRefusal.InvalidName),
            service.createRoom(spaceId, " ", RoomType.TEXT_CHANNEL, everyone),
        )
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
    fun createRoom_plainMember_isRefusedNotAdmin() = runTest {
        seed(localRole = RoomMemberRole.MEMBER)

        assertEquals(
            CreateResult.Refused(SpaceEventRefusal.NotAdmin),
            service.createRoom(spaceId, "new", RoomType.TEXT_CHANNEL, everyone),
        )
        assertTrue(writes.isEmpty())
    }

    @Test
    fun createRoom_owner_writesGenesisThenAccessThenLinkThenReconciles() = runTest {
        seed()
        val created = RoomId(Uuid.random())
        projector.createdRoomId = created

        val result = service.createRoom(spaceId, " new ", RoomType.TEXT_CHANNEL, everyone)

        assertEquals(CreateResult.Created(created), result)
        assertEquals(listOf(Write.ROOM_CREATED, Write.SPACE_ROOM_ACCESS, Write.SPACE_ROOM_LINK), kinds())
        val link = writes.single { it.kind == Write.SPACE_ROOM_LINK }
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
        projector.createdRoomId = created

        service.createRoom(spaceId, "new", RoomType.TEXT_CHANNEL, everyone)

        val draft = assertIs<RoomCreatedDraft>(writes.first().detail)
        val control = SpaceViewReader(rooms, spaceRepository, crypto).control(spaceId)!!
        val linked = control.copy(
            catalog = control.catalog.copy(access = control.catalog.access + ((created to control.defaultRoleId) to everyone)),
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
        controlRows = controlRows + crowd
        commitControl()

        service.createRoom(spaceId, "new", RoomType.TEXT_CHANNEL, everyone)

        val draft = assertIs<RoomCreatedDraft>(writes.first().detail)
        assertEquals(MAX_ROOM_CREATED_MEMBERS, draft.memberAccountIds.size)
        assertTrue(spaceOwner in draft.memberAccountIds && local in draft.memberAccountIds)
        assertEquals(
            controlRows.count { it.status == RoomMemberStatus.ACTIVE } - MAX_ROOM_CREATED_MEMBERS,
            writes.count { it.kind == Write.MEMBER_ADD },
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
        controlRows = controlRows + bans
        commitControl()

        service.createRoom(spaceId, "new", RoomType.TEXT_CHANNEL, everyone)

        assertEquals(MAX_WIRE_ID_LIST, assertIs<RoomCreatedDraft>(writes.first().detail).bans.size)
        val link = writes.single { it.kind == Write.SPACE_ROOM_LINK }
        val late = writes.filter { it.kind == Write.MEMBER_BAN }
        assertEquals(4, late.size)
        assertTrue(late.all { it.cause == link.id })
    }

    @Test
    fun createRoom_nonOwnerAdmin_leavesRoomAdminsAndInvitesToTheOwner() = runTest {
        seed(localRole = RoomMemberRole.ADMIN)

        service.createRoom(spaceId, "new", RoomType.TEXT_CHANNEL, everyone)

        assertEquals(listOf(Write.ROOM_CREATED, Write.SPACE_ROOM_ACCESS, Write.SPACE_ROOM_LINK), kinds())
        assertEquals(spaceOwner, assertIs<RoomCreatedDraft>(writes.first().detail).owner)
        assertTrue(spaceOwner in assertIs<RoomCreatedDraft>(writes.first().detail).memberAccountIds)
    }

    // --- policy --------------------------------------------------------------------------------------------

    private suspend fun defaultRole(): RoleId = SpaceIds.defaultRoleId(crypto, spaceId)
    private val customRole = RoleId(Uuid.parse("6f1c2a3e-0000-4000-8000-0000000000d1"))
    private val unknownRole = RoleId(Uuid.parse("6f1c2a3e-0000-4000-8000-0000000000d2"))

    /** The seeded catalog with [customRole] live and held by [holders]. */
    private fun withCustomRole(vararg holders: AccountId) {
        val catalog = spaceRepository.catalogs.getValue(spaceId)
        spaceRepository.catalogs[spaceId] = catalog.copy(
            roles = listOf(customRole),
            assignments = holders.associateWith { setOf(customRole) },
        )
    }

    @Test
    fun setRoleAccess_unlinkedRoom_isRefusedRoomNotFound() = runTest {
        seed()

        assertRefused(SpaceEventRefusal.RoomNotFound, service.setRoleAccess(spaceId, unlinked, defaultRole(), everyone))
    }

    @Test
    fun setRoleAccess_unknownRole_isRefusedRoleNotFound() = runTest {
        seed()

        assertRefused(SpaceEventRefusal.RoleNotFound, service.setRoleAccess(spaceId, chat, unknownRole, everyone))
    }

    @Test
    fun setRoleAccess_defaultRole_writesControlThenReconciles() = runTest {
        seed()

        val outcome = service.setRoleAccess(spaceId, chat, defaultRole(), setOf(AccessBit.READ))

        assertEquals(SpaceEventOutcome.Published, outcome)
        assertEquals(listOf(Write.SPACE_ROOM_ACCESS), kinds())
        assertEquals(spaceId.roomId, writes[0].roomId)
        assertEquals(Triple(chat, defaultRole(), setOf(AccessBit.READ)), writes[0].detail)
        assertEquals(listOf(Written::class, Reconciled::class), journal.map { it::class })
    }

    @Test
    fun setRoleAccess_customRole_writesTheRolesEntry() = runTest {
        seed()
        withCustomRole()

        assertEquals(SpaceEventOutcome.Published, service.setRoleAccess(spaceId, staff, customRole, everyone))

        assertEquals(Triple(staff, customRole, everyone), writes.single().detail)
        assertEquals(Reconciled(spaceId), journal.last())
    }

    @Test
    fun setRoleAccess_plainMember_isRefusedNotAdmin() = runTest {
        seed(localRole = RoomMemberRole.MEMBER)

        assertRefused(SpaceEventRefusal.NotAdmin, service.setRoleAccess(spaceId, chat, defaultRole(), everyone))
    }

    // --- custom roles --------------------------------------------------------------------------------------

    @Test
    fun createRole_admin_writesRoleCreatedWithTheFieldsAndReturnsItsId() = runTest {
        seed()

        val result = service.createRole(spaceId, mapOf("name" to "Staff", "colour" to "#FF0000"))

        val created = assertIs<CreateResult.Created<RoleId>>(result)
        assertEquals(Write.ROLE_CREATED, writes.single().kind)
        assertEquals(
            created.value to listOf(MetadataEntry("name", "Staff"), MetadataEntry("colour", "#FF0000")),
            writes.single().detail,
        )
        assertEquals(spaceId.roomId, writes.single().roomId)
        assertTrue(reconciles.isEmpty(), "a new role holds no bits, so no room changes")
    }

    @Test
    fun createRole_twice_mintsDistinctIds() = runTest {
        seed()

        val first = assertIs<CreateResult.Created<RoleId>>(service.createRole(spaceId, mapOf("name" to "A")))
        val second = assertIs<CreateResult.Created<RoleId>>(service.createRole(spaceId, mapOf("name" to "B")))

        assertNotEquals(first.value, second.value)
    }

    @Test
    fun createRole_plainMember_isRefusedNotAdmin() = runTest {
        seed(localRole = RoomMemberRole.MEMBER)

        assertEquals(
            CreateResult.Refused(SpaceEventRefusal.NotAdmin),
            service.createRole(spaceId, mapOf("name" to "Staff")),
        )
        assertTrue(writes.isEmpty())
    }

    @Test
    fun createRole_blankNameOrBadKey_isRefused() = runTest {
        seed()

        assertEquals(
            CreateResult.Refused(SpaceEventRefusal.InvalidName),
            service.createRole(spaceId, mapOf("name" to " ")),
        )
        assertEquals(
            CreateResult.Refused(SpaceEventRefusal.InvalidMetadata),
            service.createRole(spaceId, mapOf("Bad Key" to "x")),
        )
        assertTrue(writes.isEmpty())
    }

    @Test
    fun setRoleMetadata_customAndDefaultRole_isWrittenAsGiven() = runTest {
        seed()
        withCustomRole()

        assertEquals(
            SpaceEventOutcome.Published,
            service.setRoleMetadata(spaceId, customRole, mapOf("hoist" to "true"))
        )
        assertEquals(
            SpaceEventOutcome.Published,
            service.setRoleMetadata(spaceId, defaultRole(), mapOf("name" to "Everyone"))
        )

        assertEquals(listOf(Write.ROLE_METADATA, Write.ROLE_METADATA), kinds())
        assertEquals(customRole to listOf(MetadataEntry("hoist", "true")), writes[0].detail)
        assertEquals(defaultRole() to listOf(MetadataEntry("name", "Everyone")), writes[1].detail)
    }

    @Test
    fun setRoleMetadata_unknownRole_isRefusedRoleNotFound() = runTest {
        seed()

        assertRefused(
            SpaceEventRefusal.RoleNotFound,
            service.setRoleMetadata(spaceId, unknownRole, mapOf("name" to "x"))
        )
    }

    @Test
    fun setRoleMetadata_badKey_isRefusedInvalidMetadata() = runTest {
        seed()
        withCustomRole()

        assertRefused(
            SpaceEventRefusal.InvalidMetadata,
            service.setRoleMetadata(spaceId, customRole, mapOf("Bad Key" to "x"))
        )
    }

    @Test
    fun assignRole_activeMember_writesControlThenReconciles() = runTest {
        seed()
        withCustomRole()

        val outcome = service.assignRole(spaceId, member, customRole)

        assertEquals(SpaceEventOutcome.Published, outcome)
        assertEquals(listOf(Write.ROLE_ASSIGN), kinds())
        assertEquals(member, writes[0].target)
        assertEquals(customRole, writes[0].detail)
        assertEquals(listOf(Written::class, Reconciled::class), journal.map { it::class })
    }

    @Test
    fun assignRole_unknownOrDefaultRole_isRefusedRoleNotFound() = runTest {
        seed()
        withCustomRole()

        assertRefused(SpaceEventRefusal.RoleNotFound, service.assignRole(spaceId, member, unknownRole))
        assertRefused(SpaceEventRefusal.RoleNotFound, service.assignRole(spaceId, member, defaultRole()))
    }

    @Test
    fun assignRole_nonActiveOrAlreadyHolding_isRefusedTargetNotEligible() = runTest {
        seed()
        withCustomRole(member)

        assertRefused(SpaceEventRefusal.TargetNotEligible, service.assignRole(spaceId, invited, customRole))
        assertRefused(SpaceEventRefusal.TargetNotEligible, service.assignRole(spaceId, banned, customRole))
        assertRefused(SpaceEventRefusal.TargetNotEligible, service.assignRole(spaceId, outsider, customRole))
        assertRefused(SpaceEventRefusal.TargetNotEligible, service.assignRole(spaceId, member, customRole))
    }

    @Test
    fun assignRole_plainMember_isRefusedNotAdmin() = runTest {
        seed(localRole = RoomMemberRole.MEMBER)
        withCustomRole()

        assertRefused(SpaceEventRefusal.NotAdmin, service.assignRole(spaceId, admin, customRole))
    }

    @Test
    fun unassignRole_holder_writesControlThenReconciles() = runTest {
        seed()
        withCustomRole(member)

        val outcome = service.unassignRole(spaceId, member, customRole)

        assertEquals(SpaceEventOutcome.Published, outcome)
        assertEquals(listOf(Write.ROLE_UNASSIGN), kinds())
        assertEquals(member, writes[0].target)
        assertEquals(customRole, writes[0].detail)
        assertEquals(Reconciled(spaceId), journal.last())
    }

    @Test
    fun unassignRole_nonHolderOrUnknownRole_isRefused() = runTest {
        seed()
        withCustomRole(member)

        assertRefused(SpaceEventRefusal.TargetNotEligible, service.unassignRole(spaceId, admin, customRole))
        assertRefused(SpaceEventRefusal.RoleNotFound, service.unassignRole(spaceId, member, unknownRole))
        assertRefused(SpaceEventRefusal.RoleNotFound, service.unassignRole(spaceId, member, defaultRole()))
    }

    @Test
    fun deleteRole_customRole_writesControlThenReconciles() = runTest {
        seed()
        withCustomRole(member)

        val outcome = service.deleteRole(spaceId, customRole)

        assertEquals(SpaceEventOutcome.Published, outcome)
        assertEquals(listOf(Write.ROLE_DELETED), kinds())
        assertEquals(customRole, writes[0].detail)
        assertEquals(listOf(Written::class, Reconciled::class), journal.map { it::class })
    }

    @Test
    fun deleteRole_defaultOrUnknownRole_isRefusedRoleNotFound() = runTest {
        seed()
        withCustomRole()

        assertRefused(SpaceEventRefusal.RoleNotFound, service.deleteRole(spaceId, defaultRole()))
        assertRefused(SpaceEventRefusal.RoleNotFound, service.deleteRole(spaceId, unknownRole))
    }

    @Test
    fun deleteRole_plainMember_isRefusedNotAdmin() = runTest {
        seed(localRole = RoomMemberRole.MEMBER)
        withCustomRole()

        assertRefused(SpaceEventRefusal.NotAdmin, service.deleteRole(spaceId, customRole))
    }

    @Test
    fun start_withCustomRoles_listsTheDefaultRoleFirstWithMetadataPerRoomBitsAndHolders() =
        runTest(UnconfinedTestDispatcher()) {
            seed(localRole = RoomMemberRole.MEMBER)
            withCustomRole(member)
            val catalog = spaceRepository.catalogs.getValue(spaceId)
            spaceRepository.catalogs[spaceId] = catalog.copy(
                access = catalog.access + ((staff to customRole) to setOf(AccessBit.READ)),
            )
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
            val ref = MediaRef(fileIdOfName("icon.png"), "image/png", 120L, DagPayload.PixelSize(8, 6))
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

        assertEquals(listOf(Write.SPACE_ROOM_SETTING), kinds())
        assertEquals(chat to RoomSettingEntries.archived(true), writes[0].detail)
        assertEquals(Reconciled(spaceId), journal.last())
    }

    @Test
    fun setJoinPolicy_open_writesControlThenReconciles() = runTest {
        seed()
        foldControlWrites()

        service.setJoinPolicy(spaceId, JoinPolicy.OPEN)

        assertEquals(listOf(Write.SETTING), kinds())
        assertEquals(RoomSettingEntries.joinPolicy(JoinPolicy.OPEN), writes[0].detail)
        assertEquals(spaceId.roomId, writes[0].roomId)
        assertEquals(Reconciled(spaceId), journal.last())
    }

    @Test
    fun archiveSpace_owner_archivesTheControlRoomThenReconciles() = runTest {
        seed()
        foldControlWrites()

        assertEquals(SpaceEventOutcome.Published, service.archiveSpace(spaceId))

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

        assertEquals(SpaceEventOutcome.Published, outcome)
        assertEquals(
            listOf(MetadataEntry("name", "Renamed"), MetadataEntry("topic", null)),
            writes.single().detail,
        )
    }

    @Test
    fun setSpaceMetadata_blankName_isRefusedInvalidName() = runTest {
        seed()

        assertRefused(SpaceEventRefusal.InvalidName, service.setSpaceMetadata(spaceId, mapOf("name" to " ")))
    }

    @Test
    fun setSpaceMetadata_badKey_isRefusedInvalidMetadata() = runTest {
        seed()

        assertRefused(SpaceEventRefusal.InvalidMetadata, service.setSpaceMetadata(spaceId, mapOf("Bad Key" to "x")))
    }

    @Test
    fun setSpaceMetadata_overTheTextBudget_isRefusedInvalidMetadata() = runTest {
        seed()

        val outcome = service.setSpaceMetadata(spaceId, mapOf("topic" to "x".repeat(config.value.metadataBudgetBytes)))

        assertRefused(SpaceEventRefusal.InvalidMetadata, outcome)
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

        assertEquals(SpaceEventOutcome.Published, outcome)
        val entry = projector.spaceMedia.single().single()
        assertEquals(SpaceMediaKeys.ICON, entry.key)
        assertEquals(fileIdOfName("icon.png"), entry.ref?.fileId)
        assertEquals(attachments.confirmed.map { it.fileId }, listOf(fileIdOfName("icon.png")))
        assertTrue(attachments.released.isEmpty())
    }

    @Test
    fun setSpaceMedia_remove_publishesANullRef() = runTest {
        seed()

        val outcome = service.setSpaceMedia(spaceId, mapOf(SpaceMediaKeys.BANNER to ProfileImageChange.Remove))

        assertEquals(SpaceEventOutcome.Published, outcome)
        assertEquals(listOf(MediaEntry(SpaceMediaKeys.BANNER, null)), projector.spaceMedia.single())
    }

    @Test
    fun setSpaceMedia_keepOnly_writesNothingNew() = runTest {
        seed()

        service.setSpaceMedia(spaceId, mapOf(SpaceMediaKeys.ICON to ProfileImageChange.Keep))

        assertTrue(projector.spaceMedia.single().isEmpty())
    }

    @Test
    fun setSpaceMedia_unknownWellFormedKey_isPublished() = runTest {
        seed()

        val outcome = service.setSpaceMedia(spaceId, mapOf("poster" to picture("poster.png")))

        assertEquals(SpaceEventOutcome.Published, outcome)
        assertEquals("poster", projector.spaceMedia.single().single().key)
    }

    @Test
    fun setSpaceMedia_malformedKey_isRefusedInvalidMetadata() = runTest {
        seed()

        val outcome = service.setSpaceMedia(spaceId, mapOf("Bad Key" to ProfileImageChange.Remove))

        assertRefused(SpaceEventRefusal.InvalidMetadata, outcome)
        assertTrue(writes.isEmpty())
    }

    @Test
    fun setSpaceMedia_asMember_isRefusedNotAdmin() = runTest {
        seed(localRole = RoomMemberRole.MEMBER)

        val outcome = service.setSpaceMedia(spaceId, mapOf(SpaceMediaKeys.ICON to picture("icon.png")))

        assertRefused(SpaceEventRefusal.NotAdmin, outcome)
        assertTrue(attachments.prepareCalls.isEmpty())
    }

    @Test
    fun setSpaceMedia_pictureOverTheLimit_isRefusedImageTooLarge() = runTest {
        seed()

        val outcome = service.setSpaceMedia(spaceId, mapOf(SpaceMediaKeys.ICON to picture("big.png", size = 5000L)))

        assertRefused(SpaceEventRefusal.ImageTooLarge, outcome)
        assertTrue(writes.isEmpty())
    }

    @Test
    fun setSpaceMedia_nonImage_isRefusedImageUnreadable() = runTest {
        seed()

        val outcome = service.setSpaceMedia(spaceId, mapOf(SpaceMediaKeys.ICON to picture("a.txt", "text/plain")))

        assertRefused(SpaceEventRefusal.ImageUnreadable, outcome)
    }

    @Test
    fun setSpaceMedia_publishFails_releasesThePinnedPicture() = runTest {
        seed()
        projector.failOn = Write.SPACE_METADATA

        val outcome = service.setSpaceMedia(spaceId, mapOf(SpaceMediaKeys.ICON to picture("icon.png")))

        assertRefused(SpaceEventRefusal.HistoryIncomplete, outcome)
        assertEquals(1, attachments.released.size)
        assertTrue(attachments.confirmed.isEmpty())
    }

    @Test
    fun setRoomMetadata_linkedRoom_isWrittenToTheControlRoom() = runTest {
        seed()

        service.setRoomMetadata(spaceId, chat, mapOf("category" to "General"))

        assertEquals(Write.SPACE_ROOM_METADATA, writes.single().kind)
        assertEquals(chat to listOf(MetadataEntry("category", "General")), writes.single().detail)
    }

    @Test
    fun setRoomMetadata_unlinkedRoom_isRefusedRoomNotFound() = runTest {
        seed()

        assertRefused(
            SpaceEventRefusal.RoomNotFound,
            service.setRoomMetadata(spaceId, unlinked, mapOf("category" to "x"))
        )
    }

    // --- invitations and offers ----------------------------------------------------------------------------

    @Test
    fun invite_plainMember_isRefusedNotAdmin() = runTest {
        seed(localRole = RoomMemberRole.MEMBER)

        assertRefused(SpaceEventRefusal.NotAdmin, service.invite(spaceId, outsider))
    }

    @Test
    fun invite_unknownAccount_isRefusedUnknownAccount() = runTest {
        seed()

        assertRefused(SpaceEventRefusal.UnknownAccount, service.invite(spaceId, stranger))
    }

    @Test
    fun invite_activeOrBannedTarget_isRefusedTargetNotEligible() = runTest {
        seed()

        assertRefused(SpaceEventRefusal.TargetNotEligible, service.invite(spaceId, member))
        assertRefused(SpaceEventRefusal.TargetNotEligible, service.invite(spaceId, banned))
    }

    @Test
    fun invite_outsider_writesControlInviteThenReconcilesThenSendsTheOffer() = runTest {
        seed()

        val outcome = service.invite(spaceId, outsider)

        assertEquals(SpaceEventOutcome.Published, outcome)
        assertEquals(listOf(Write.MEMBER_INVITE), kinds())
        assertEquals(spaceId.roomId, writes[0].roomId)
        assertEquals(listOf(Written::class, Reconciled::class, SentOffer::class), journal.map { it::class })
    }

    @Test
    fun invite_alreadyInvited_onlySendsTheOfferAgain() = runTest {
        seed()

        val outcome = service.invite(spaceId, invited)

        assertEquals(SpaceEventOutcome.Published, outcome)
        assertEquals(emptyList(), kinds())
        assertEquals(listOf(SentOffer::class), journal.map { it::class })
        assertEquals(invited, offers.single().target)
    }

    @Test
    fun invite_outsider_offerCarriesTheInviteParentsAndTheAdminsAsCandidates() = runTest {
        seed()
        reconciler.onReconcile = { projector.publishMemberInvite(chat, outsider, writes.last().id) }

        service.invite(spaceId, outsider)

        val sent = offers.single()
        assertEquals(outsider, sent.target)
        assertEquals(spaceId, sent.offer.spaceId)
        assertEquals(frontier(spaceId.roomId), sent.offer.controlParents)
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

        assertRefused(SpaceEventRefusal.SpaceClosed, service.shareOffer(spaceId, outsider))
    }

    @Test
    fun shareOffer_openSpace_anyMemberSendsTheCurrentFrontiersWithoutWriting() = runTest {
        seed(localRole = RoomMemberRole.MEMBER, joinPolicy = JoinPolicy.OPEN)

        val outcome = service.shareOffer(spaceId, outsider)

        assertEquals(SpaceEventOutcome.Published, outcome)
        assertTrue(writes.isEmpty())
        val offer = offers.single().offer
        assertEquals(frontier(spaceId.roomId), offer.controlParents)
        assertEquals(frontier(chat), offer.roomParents.single().parents)
    }

    @Test
    fun shareOffer_alreadyActiveTarget_isRefusedTargetNotEligible() = runTest {
        seed(joinPolicy = JoinPolicy.OPEN)

        assertRefused(SpaceEventRefusal.TargetNotEligible, service.shareOffer(spaceId, member))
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
    fun acceptOffer_storedOffer_joinsTheControlRoomOnTheOffersParentsAndCandidates() = runTest {
        seed(localRole = RoomMemberRole.MEMBER, localStatus = RoomMemberStatus.INVITED)
        val offer = storeOffer()

        val outcome = service.acceptOffer(spaceId, admin)

        assertEquals(SpaceEventOutcome.Published, outcome)
        val join = writes.single()
        assertEquals(Write.MEMBER_JOIN, join.kind)
        assertEquals(spaceId.roomId, join.roomId)
        assertEquals(offer.controlParents to setOf(admin), join.detail)
    }

    @Test
    fun acceptOffer_storedOffer_asksTheOffersCandidatesForTheMissingControlParents() = runTest {
        seed(localRole = RoomMemberRole.MEMBER, localStatus = RoomMemberStatus.INVITED)
        val offer = storeOffer()

        service.acceptOffer(spaceId, admin)

        assertEquals(
            listOf(SyncRequest(spaceId.roomId, offer.controlParents, null, setOf(admin))),
            sync.requests,
        )
    }

    @Test
    fun acceptOffer_joinFoldedAndIgnoredWithOnlyOwnNodesOnTheFrontier_joinsNothingAgain() = runTest {
        seed(localRole = RoomMemberRole.MEMBER, localStatus = RoomMemberStatus.INVITED)
        storeOffer()
        service.acceptOffer(spaceId, admin)
        messages.updateOrphanedFlag(writes.single().id, false)

        service.acceptOffer(spaceId, admin)

        assertEquals(1, writes.count { it.kind == Write.MEMBER_JOIN })
    }

    @Test
    fun acceptOffer_ignoredJoinAndASinceArrivedForeignNode_joinsAgain() = runTest {
        seed(localRole = RoomMemberRole.MEMBER, localStatus = RoomMemberStatus.INVITED)
        storeOffer()
        service.acceptOffer(spaceId, admin)
        val join = writes.single()
        messages.updateOrphanedFlag(join.id, false)
        messages.insert(
            DagPayload.RoomEvent(
                messageId = MessageId(Uuid.random()),
                roomId = spaceId.roomId,
                senderAccountId = admin,
                authorDeviceId = PeerId("admin-device"),
                prevIds = listOf(join.id),
                createdAt = epochSeconds(50),
                eventBytes = RoomEventPayload.MemberInvite(local, null).encode(),
            ),
            isOrphaned = false,
            ancestryComplete = true,
            verificationState = VerificationState.VERIFIED,
        )

        service.acceptOffer(spaceId, admin)

        assertEquals(2, writes.count { it.kind == Write.MEMBER_JOIN })
    }

    @Test
    fun acceptOffer_joinAlreadyOutstanding_joinsNothingTwice() = runTest {
        seed(localRole = RoomMemberRole.MEMBER, localStatus = RoomMemberStatus.INVITED)
        storeOffer()
        service.acceptOffer(spaceId, admin)

        val outcome = service.acceptOffer(spaceId, admin)

        assertEquals(SpaceEventOutcome.Published, outcome)
        assertEquals(1, writes.count { it.kind == Write.MEMBER_JOIN })
    }

    @Test
    fun acceptOffer_noStoredOffer_isRefusedOfferNotFound() = runTest {
        seed(localRole = RoomMemberRole.MEMBER, localStatus = RoomMemberStatus.INVITED)

        assertRefused(SpaceEventRefusal.OfferNotFound, service.acceptOffer(spaceId, admin))
    }

    @Test
    fun acceptOffer_offerWithoutParents_isRefusedOfferNotFound() = runTest {
        seed(localRole = RoomMemberRole.MEMBER, localStatus = RoomMemberStatus.INVITED)
        storeOffer(controlParents = emptyList())

        assertRefused(SpaceEventRefusal.OfferNotFound, service.acceptOffer(spaceId, admin))
    }

    @Test
    fun acceptOffer_localBanned_isRefusedBanned() = runTest {
        seed(localRole = RoomMemberRole.MEMBER, localStatus = RoomMemberStatus.BANNED)
        storeOffer()

        assertRefused(SpaceEventRefusal.Banned, service.acceptOffer(spaceId, admin))
    }

    @Test
    fun acceptOffer_globalSpaceId_isRefusedSpaceNotFound() = runTest {
        seed(localRole = RoomMemberRole.MEMBER, localStatus = RoomMemberStatus.INVITED)

        assertRefused(SpaceEventRefusal.SpaceNotFound, service.acceptOffer(SpaceId(RoomId.GLOBAL), admin))
        assertTrue(writes.isEmpty())
    }

    @Test
    fun acceptOffer_moreCandidatesThanTheWireHolds_capsBothThePushAndTheFrontierSync() = runTest {
        seed(localRole = RoomMemberRole.MEMBER, localStatus = RoomMemberStatus.INVITED)
        val candidates = (0 until MAX_WIRE_ID_LIST + 5).map { AccountId("candidate-$it") }
        val parents = listOf(MessageId(Uuid.random()))
        spaceRepository.upsertOffer(
            StoredSpaceOffer(spaceId, admin, parents, emptyMap(), candidates, "Club", epochStart),
        )

        service.acceptOffer(spaceId, admin)

        val expected = candidates.take(MAX_WIRE_ID_LIST).toSet()
        assertEquals(parents to expected, writes.single().detail)
        assertEquals(listOf(SyncRequest(spaceId.roomId, parents, null, expected)), sync.requests)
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

        assertEquals(SpaceEventOutcome.Published, service.acceptOffer(spaceId, admin))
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
    fun leave_ownerWithoutSuccessor_isRefusedInvalidSuccessor() = runTest {
        seed()

        assertRefused(SpaceEventRefusal.InvalidSuccessor, service.leave(spaceId))
    }

    @Test
    fun leave_ownerNamingAnInviteeOrHimself_isRefusedInvalidSuccessor() = runTest {
        seed()

        assertRefused(SpaceEventRefusal.InvalidSuccessor, service.leave(spaceId, invited))
        assertRefused(SpaceEventRefusal.InvalidSuccessor, service.leave(spaceId, local))
    }

    @Test
    fun leave_memberNamingASuccessor_isRefusedInvalidSuccessor() = runTest {
        seed(localRole = RoomMemberRole.MEMBER)

        assertRefused(SpaceEventRefusal.InvalidSuccessor, service.leave(spaceId, admin))
    }

    @Test
    fun leave_owner_handsTheSpaceOverInTheControlRoomThenEveryOwnedRoomThenReconciles() = runTest {
        seed()

        val outcome = service.leave(spaceId, admin)

        assertEquals(SpaceEventOutcome.Published, outcome)
        assertEquals(List(3) { Write.MEMBER_REMOVE }, kinds())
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
        rooms.commitFold(
            chat, "chat", RoomType.TEXT_CHANNEL, spaceId, RoomSettings(emptySet(), JoinPolicy.CLOSED, false, null),
            listOf(row(local, RoomMemberRole.OWNER), row(admin, RoomMemberRole.MEMBER, RoomMemberStatus.BANNED)),
            emptyMap(),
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

        carrier.acks.emit(MessageAck(writes[0].id, local))
        carrier.acks.emit(MessageAck(writes[1].id, admin))
        carrier.acks.emit(MessageAck(writes[2].id, admin))
        runCurrent()
        assertEquals(
            setOf(spaceId),
            service.handovers.value,
            "the control node is still unacknowledged by another account"
        )

        carrier.acks.emit(MessageAck(writes[0].id, admin))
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

        assertEquals(SpaceEventOutcome.Published, outcome)
        assertEquals(listOf(Written::class, Reconciled::class), journal.map { it::class })
        assertEquals(Write.MEMBER_REMOVE, writes.single().kind)
        assertEquals(spaceId.roomId, writes.single().roomId)
        assertEquals(member, writes.single().target)
    }

    @Test
    fun kick_owner_isRefusedOwnerIrrevocable() = runTest {
        seed(localRole = RoomMemberRole.ADMIN)

        assertRefused(SpaceEventRefusal.OwnerIrrevocable, service.kick(spaceId, spaceOwner))
    }

    @Test
    fun kick_accountOutsideTheSpace_isRefusedTargetNotEligible() = runTest {
        seed()

        assertRefused(SpaceEventRefusal.TargetNotEligible, service.kick(spaceId, outsider))
        assertRefused(SpaceEventRefusal.TargetNotEligible, service.kick(spaceId, invited))
    }

    @Test
    fun ban_member_bansInControlThenReconciles() = runTest {
        seed()

        service.ban(spaceId, member)

        assertEquals(listOf(Written::class, Reconciled::class), journal.map { it::class })
        assertEquals(Write.MEMBER_BAN, writes.single().kind)
        assertEquals(spaceId.roomId, writes.single().roomId)
    }

    @Test
    fun ban_owner_isRefusedOwnerIrrevocable() = runTest {
        seed(localRole = RoomMemberRole.ADMIN)

        assertRefused(SpaceEventRefusal.OwnerIrrevocable, service.ban(spaceId, spaceOwner))
    }

    @Test
    fun ban_alreadyBanned_isRefusedTargetNotEligible() = runTest {
        seed()

        assertRefused(SpaceEventRefusal.TargetNotEligible, service.ban(spaceId, banned))
    }

    @Test
    fun ban_unknownAccountWithoutARow_isRefusedUnknownAccount() = runTest {
        seed()

        assertRefused(SpaceEventRefusal.UnknownAccount, service.ban(spaceId, stranger))
    }

    @Test
    fun unban_bannedAccount_unbansInControlThenReconciles() = runTest {
        seed()

        service.unban(spaceId, banned)

        assertEquals(listOf(Written::class, Reconciled::class), journal.map { it::class })
        assertEquals(Write.MEMBER_UNBAN, writes.single().kind)
        assertEquals(spaceId.roomId, writes.single().roomId)
    }

    @Test
    fun unban_notBanned_isRefusedTargetNotEligible() = runTest {
        seed()

        assertRefused(SpaceEventRefusal.TargetNotEligible, service.unban(spaceId, member))
    }

    @Test
    fun withdrawInvite_invitedAccount_removesFromControlThenReconciles() = runTest {
        seed()

        service.withdrawInvite(spaceId, invited)

        assertEquals(listOf(Written::class, Reconciled::class), journal.map { it::class })
        assertEquals(Write.MEMBER_REMOVE, writes.single().kind)
        assertEquals(invited, writes.single().target)
    }

    @Test
    fun withdrawInvite_activeMember_isRefusedTargetNotEligible() = runTest {
        seed()

        assertRefused(SpaceEventRefusal.TargetNotEligible, service.withdrawInvite(spaceId, member))
    }

    @Test
    fun grantAdmin_member_promotesInControlThenReconciles() = runTest {
        seed()

        service.grantAdmin(spaceId, member)

        assertEquals(listOf(Written::class, Reconciled::class), journal.map { it::class })
        assertEquals(Write.ADD_ADMIN, writes.single().kind)
        assertEquals(spaceId.roomId, writes.single().roomId)
    }

    @Test
    fun grantAdmin_alreadyAdminOrInvited_isRefusedTargetNotEligible() = runTest {
        seed()

        assertRefused(SpaceEventRefusal.TargetNotEligible, service.grantAdmin(spaceId, admin))
        assertRefused(SpaceEventRefusal.TargetNotEligible, service.grantAdmin(spaceId, invited))
    }

    @Test
    fun revokeAdmin_admin_demotesInControlThenReconciles() = runTest {
        seed()

        service.revokeAdmin(spaceId, admin)

        assertEquals(listOf(Written::class, Reconciled::class), journal.map { it::class })
        assertEquals(Write.REMOVE_ADMIN, writes.single().kind)
        assertEquals(spaceId.roomId, writes.single().roomId)
    }

    @Test
    fun revokeAdmin_owner_isRefusedOwnerIrrevocable() = runTest {
        seed(localRole = RoomMemberRole.ADMIN)

        assertRefused(SpaceEventRefusal.OwnerIrrevocable, service.revokeAdmin(spaceId, spaceOwner))
    }

    @Test
    fun revokeAdmin_plainMember_isRefusedTargetNotEligible() = runTest {
        seed()

        assertRefused(SpaceEventRefusal.TargetNotEligible, service.revokeAdmin(spaceId, member))
    }

    @Test
    fun kick_unchainableControlFrontier_isRefusedHistoryIncomplete() = runTest {
        seed()
        projector.failOn = Write.MEMBER_REMOVE

        val outcome = service.kick(spaceId, member)

        assertEquals(SpaceEventOutcome.Refused(SpaceEventRefusal.HistoryIncomplete), outcome)
        assertTrue(writes.isEmpty())
    }

    @Test
    fun createSpace_unchainableFrontier_isRefusedHistoryIncomplete() = runTest {
        seed()
        projector.failOn = Write.SPACE_CREATED

        assertEquals(CreateResult.Refused(SpaceEventRefusal.HistoryIncomplete), service.createSpace("Club"))
        assertTrue(writes.isEmpty())
    }

    @Test
    fun createRoom_unchainableFrontier_isRefusedHistoryIncomplete() = runTest {
        seed()
        projector.failOn = Write.ROOM_CREATED

        assertEquals(
            CreateResult.Refused(SpaceEventRefusal.HistoryIncomplete),
            service.createRoom(spaceId, "new", RoomType.TEXT_CHANNEL, everyone),
        )
        assertTrue(writes.isEmpty())
    }

    @Test
    fun createRole_unchainableFrontier_isRefusedHistoryIncomplete() = runTest {
        seed()
        projector.failOn = Write.ROLE_CREATED

        assertEquals(
            CreateResult.Refused(SpaceEventRefusal.HistoryIncomplete),
            service.createRole(spaceId, mapOf("name" to "Staff")),
        )
        assertTrue(writes.isEmpty())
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
        spaceRepository.catalogs[spaceId] = spaceRepository.catalogOf(spaceId).let {
            it.copy(links = it.links + (chat to RoomType.VOICE_CHANNEL))
        }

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
    fun start_localNotActive_listsNoSpace() = runTest(UnconfinedTestDispatcher()) {
        seed(localRole = RoomMemberRole.MEMBER, localStatus = RoomMemberStatus.INVITED)

        assertTrue(started().isEmpty())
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
