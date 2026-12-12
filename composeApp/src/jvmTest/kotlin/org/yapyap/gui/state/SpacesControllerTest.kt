package org.yapyap.gui.state

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.yapyap.gui.copy.RefusalText
import org.yapyap.gui.prefs.RailSlot
import org.yapyap.gui.prefs.SpaceRail
import org.yapyap.gui.prefs.SpaceRailEntry
import org.yapyap.gui.prefs.UiPreferencesController
import org.yapyap.gui.session.ToastKind
import org.yapyap.media.Media
import org.yapyap.orchestrator.runtime.OrchestratorRuntime
import org.yapyap.orchestrator.runtime.account.AccountService
import org.yapyap.orchestrator.runtime.admin.AdminService
import org.yapyap.orchestrator.runtime.call.CallService
import org.yapyap.orchestrator.runtime.config.ConfigService
import org.yapyap.orchestrator.runtime.file.FileTransferService
import org.yapyap.orchestrator.runtime.identity.AccountAvailability
import org.yapyap.orchestrator.runtime.identity.AccountProfile
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.orchestrator.runtime.identity.AvailabilityLabel
import org.yapyap.orchestrator.runtime.identity.IdentityService
import org.yapyap.orchestrator.runtime.onboarding.OnboardingService
import org.yapyap.orchestrator.runtime.room.CreateRoomResult
import org.yapyap.orchestrator.runtime.room.RoomDetails
import org.yapyap.orchestrator.runtime.room.RoomEventOutcome
import org.yapyap.orchestrator.runtime.room.RoomService
import org.yapyap.orchestrator.runtime.space.CreateSpaceResult
import org.yapyap.orchestrator.runtime.space.CreateSpaceRoomResult
import org.yapyap.orchestrator.runtime.space.SpaceDetails
import org.yapyap.orchestrator.runtime.space.SpaceEventOutcome
import org.yapyap.orchestrator.runtime.space.SpaceEventRefusal
import org.yapyap.orchestrator.runtime.space.SpaceMemberView
import org.yapyap.orchestrator.runtime.space.SpaceOfferView
import org.yapyap.orchestrator.runtime.space.SpaceRoomView
import org.yapyap.orchestrator.runtime.space.SpaceService
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.AccountRole
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.JoinPolicy
import org.yapyap.protocol.RoleId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid

private const val UNUSED = "not used by SpacesController"

class SpacesControllerTest {
    private val inviter = AccountId("alice")
    private val spaceId = SpaceId(RoomId(Uuid.random()))
    private val textRoom = RoomId(Uuid.random())
    private val voiceRoom = RoomId(Uuid.random())

    private fun roomView(
        id: RoomId,
        name: String,
        type: RoomType = RoomType.TEXT_CHANNEL,
        bits: Set<AccessBit> = setOf(AccessBit.READ, AccessBit.WRITE, AccessBit.REACT),
        archived: Boolean = false,
    ) = SpaceRoomView(id, name, type, bits, bits, archived, emptyMap())

    private fun spaceDetails(
        rooms: List<SpaceRoomView>,
        archived: Boolean = false,
        localRole: RoomMemberRole = RoomMemberRole.ADMIN,
        joinPolicy: JoinPolicy = JoinPolicy.OPEN,
        members: List<SpaceMemberView> = emptyList(),
    ) = SpaceDetails(
        spaceId = spaceId,
        name = "Club",
        archived = archived,
        joinPolicy = joinPolicy,
        localRole = localRole,
        defaultRoleId = RoleId(Uuid.random()),
        metadata = emptyMap(),
        members = members,
        rooms = rooms,
    )

    private fun offer() = SpaceOfferView(spaceId, inviter, "Club", Instant.fromEpochMilliseconds(0), joining = false)

    private class FakeSpaces(
        spaces: List<SpaceDetails>,
        offers: List<SpaceOfferView> = emptyList(),
    ) : SpaceService {
        override val spaces = MutableStateFlow(spaces)
        override val offers = MutableStateFlow(offers)
        var acceptOutcome: SpaceEventOutcome = SpaceEventOutcome.Published
        var createSpaceResult: CreateSpaceResult = CreateSpaceResult.Created(SpaceId(RoomId(Uuid.random())))
        var createRoomResult: CreateSpaceRoomResult = CreateSpaceRoomResult.Created(RoomId(Uuid.random()))
        val accepted = mutableListOf<Pair<SpaceId, AccountId>>()
        val dismissed = mutableListOf<Pair<SpaceId, AccountId>>()
        val createdSpaces = mutableListOf<String>()
        var metadataOutcome: SpaceEventOutcome = SpaceEventOutcome.Published
        val metadataSets = mutableListOf<Map<String, String?>>()
        val createdRooms = mutableListOf<CreatedRoom>()

        class CreatedRoom(val name: String, val type: RoomType, val bits: Set<AccessBit>)

        override suspend fun createSpace(name: String, invites: Set<AccountId>): CreateSpaceResult {
            createdSpaces += name
            return createSpaceResult
        }

        override suspend fun createRoom(
            spaceId: SpaceId,
            name: String,
            type: RoomType,
            defaultRoleBits: Set<AccessBit>,
        ): CreateSpaceRoomResult {
            createdRooms += CreatedRoom(name, type, defaultRoleBits)
            return createRoomResult
        }

        override suspend fun acceptOffer(spaceId: SpaceId, inviter: AccountId): SpaceEventOutcome {
            accepted += spaceId to inviter
            return acceptOutcome
        }

        override suspend fun dismissOffer(spaceId: SpaceId, inviter: AccountId) {
            dismissed += spaceId to inviter
        }

        override suspend fun setRoomAccess(spaceId: SpaceId, roomId: RoomId, defaultRoleBits: Set<AccessBit>) =
            error(UNUSED)

        override suspend fun setRoomArchived(spaceId: SpaceId, roomId: RoomId, archived: Boolean) = error(UNUSED)
        override suspend fun setJoinPolicy(spaceId: SpaceId, policy: JoinPolicy) = error(UNUSED)
        override suspend fun setSpaceMetadata(spaceId: SpaceId, fields: Map<String, String?>): SpaceEventOutcome {
            metadataSets += fields
            return metadataOutcome
        }

        override suspend fun setRoomMetadata(spaceId: SpaceId, roomId: RoomId, fields: Map<String, String?>) =
            error(UNUSED)

        override suspend fun archiveSpace(spaceId: SpaceId) = error(UNUSED)
        override suspend fun unarchiveSpace(spaceId: SpaceId) = error(UNUSED)
        var inviteOutcome: SpaceEventOutcome = SpaceEventOutcome.Published
        val invited = mutableListOf<AccountId>()
        val shared = mutableListOf<AccountId>()

        override suspend fun invite(spaceId: SpaceId, target: AccountId): SpaceEventOutcome {
            invited += target
            return inviteOutcome
        }

        override suspend fun shareOffer(spaceId: SpaceId, target: AccountId): SpaceEventOutcome {
            shared += target
            return inviteOutcome
        }

        override suspend fun leave(spaceId: SpaceId, successor: AccountId?) = error(UNUSED)
        override suspend fun kick(spaceId: SpaceId, target: AccountId) = error(UNUSED)
        override suspend fun ban(spaceId: SpaceId, target: AccountId) = error(UNUSED)
        override suspend fun unban(spaceId: SpaceId, target: AccountId) = error(UNUSED)
        override suspend fun withdrawInvite(spaceId: SpaceId, target: AccountId) = error(UNUSED)
        override suspend fun grantAdmin(spaceId: SpaceId, target: AccountId) = error(UNUSED)
        override suspend fun revokeAdmin(spaceId: SpaceId, target: AccountId) = error(UNUSED)
    }

    private class SpaceRooms(private val byId: Map<RoomId, RoomDetails>) : RoomService {
        override val rooms = MutableStateFlow<List<RoomDetails>>(emptyList())
        override suspend fun room(roomId: RoomId): RoomDetails? = byId[roomId]
        override suspend fun createRoom(name: String?, members: Set<AccountId>): CreateRoomResult = error(UNUSED)
        override suspend fun addMember(roomId: RoomId, target: AccountId): RoomEventOutcome = error(UNUSED)
        override suspend fun removeMember(roomId: RoomId, target: AccountId): RoomEventOutcome = error(UNUSED)
        override suspend fun grantAdmin(roomId: RoomId, target: AccountId): RoomEventOutcome = error(UNUSED)
        override suspend fun revokeAdmin(roomId: RoomId, target: AccountId): RoomEventOutcome = error(UNUSED)
        override suspend fun leaveRoom(roomId: RoomId, successorAccountId: AccountId?): RoomEventOutcome = error(UNUSED)
    }

    private class NoIdentity : IdentityService {
        override val accounts = MutableStateFlow<List<AccountView>>(emptyList())
        override val localAccount = MutableStateFlow<AccountView?>(null)
        override suspend fun account(accountId: AccountId): AccountView? = null
        override suspend fun profile(accountId: AccountId): AccountProfile? = null
        override val profileChanges: Flow<AccountId> = emptyFlow()
    }

    private class Harness(
        val spaces: FakeSpaces,
        val controller: SpacesController,
        val prefs: UiPreferencesController,
        val toasts: MutableStateFlow<List<Pair<String, ToastKind>>>,
    )

    private fun TestScope.harness(spaces: FakeSpaces, rooms: List<RoomView>): Harness {
        val prefs = UiPreferencesController(backgroundScope, { null }, { }, { })
        val toasts = MutableStateFlow<List<Pair<String, ToastKind>>>(emptyList())
        val roomService = SpaceRooms(rooms.associate { it.view.roomId to it.details })
        val runtime = object : OrchestratorRuntime {
            override val messaging = FakeMessagingService()
            override val identity = NoIdentity()
            override val rooms = roomService
            override val spaces = spaces
            override val config: ConfigService get() = error(UNUSED)
            override val onboarding: OnboardingService get() = error(UNUSED)
            override val files: FileTransferService get() = error(UNUSED)
            override val admin: AdminService get() = error(UNUSED)
            override val account: AccountService get() = error(UNUSED)
            override val calls: CallService get() = error(UNUSED)
            override val media: Media get() = error(UNUSED)
        }
        val controller =
            SpacesController(backgroundScope, runtime, prefs) { text, kind -> toasts.value += text to kind }
        controller.start()
        return Harness(spaces, controller, prefs, toasts)
    }

    private class RoomView(val view: SpaceRoomView, val details: RoomDetails)

    private fun linked(view: SpaceRoomView) = RoomView(
        view,
        RoomDetails(
            view.roomId,
            view.name,
            view.type,
            emptyList(),
            accessBits = view.accessBits,
            hasNewerContent = false
        ),
    )

    private fun fakeSpaces(rooms: List<RoomView>, offers: List<SpaceOfferView> = emptyList()) = FakeSpaces(
        listOf(spaceDetails(rooms.map { it.view })),
        offers,
    )

    /** Titles are read from resources off the test dispatcher, so this waits in real time. */
    private suspend fun awaitSpaces(controller: SpacesController) {
        withContext(Dispatchers.Default) {
            withTimeout(10.seconds) { controller.spaces.first { list -> list.any { it.rooms.isNotEmpty() } } }
        }
    }

    private suspend fun awaitToast(h: Harness) {
        withContext(Dispatchers.Default) { withTimeout(10.seconds) { h.toasts.first { it.isNotEmpty() } } }
    }

    private suspend fun awaitIdle(controller: SpacesController) {
        withContext(Dispatchers.Default) { withTimeout(10.seconds) { controller.working.first { !it } } }
    }

    @Test
    fun spaces_linkedRooms_areListedUnderTheirSpaceWithTheirType() = runTest {
        val rooms = listOf(
            linked(roomView(textRoom, "general")),
            linked(roomView(voiceRoom, "lounge", RoomType.VOICE_CHANNEL)),
        )
        val h = harness(fakeSpaces(rooms), rooms)
        awaitSpaces(h.controller)

        val space = h.controller.spaces.value.single()
        assertEquals("Club", space.details.name)
        assertEquals(listOf("general", "lounge"), space.rooms.map { it.item.title })
        assertEquals(
            listOf(RoomType.TEXT_CHANNEL, RoomType.VOICE_CHANNEL),
            space.rooms.map { it.item.details.type },
        )
        assertTrue(space.canCreateRooms)
    }

    @Test
    fun spaces_roomBits_decideTheAccess() = runTest {
        val rooms = listOf(linked(roomView(textRoom, "general", bits = setOf(AccessBit.READ, AccessBit.REACT))))
        val h = harness(fakeSpaces(rooms), rooms)
        awaitSpaces(h.controller)

        val access = h.controller.spaces.value.single().rooms.single().access
        assertFalse(access.canWrite)
        assertTrue(access.canReact)
        assertFalse(access.canPin)
        assertFalse(access.archived)
    }

    @Test
    fun spaces_archivedRoom_readsOnlyWhateverItsBits() = runTest {
        val rooms = listOf(
            linked(roomView(textRoom, "old", bits = AccessBit.entries.toSet(), archived = true)),
        )
        val h = harness(fakeSpaces(rooms), rooms)
        awaitSpaces(h.controller)

        assertEquals(
            RoomAccess(canWrite = false, canReact = false, canPin = false, archived = true),
            h.controller.spaces.value.single().rooms.single().access,
        )
    }

    @Test
    fun spaces_archivedSpace_makesItsRoomsReadOnly() = runTest {
        val rooms = listOf(linked(roomView(textRoom, "general")))
        val spaces = FakeSpaces(
            listOf(spaceDetails(rooms.map { it.view }, archived = true)),
        )
        val h = harness(spaces, rooms)
        awaitSpaces(h.controller)

        val access = h.controller.spaces.value.single().rooms.single().access
        assertFalse(access.canWrite)
        assertTrue(access.archived)
    }

    @Test
    fun spaces_memberRole_cannotCreateRooms() = runTest {
        val rooms = listOf(linked(roomView(textRoom, "general")))
        val spaces = FakeSpaces(
            listOf(spaceDetails(rooms.map { it.view }, localRole = RoomMemberRole.MEMBER)),
        )
        val h = harness(spaces, rooms)
        awaitSpaces(h.controller)

        assertFalse(h.controller.spaces.value.single().canCreateRooms)
    }

    @Test
    fun toggleHidden_marksTheRoomHiddenAndAgainShowsIt() = runTest {
        val rooms = listOf(linked(roomView(textRoom, "general")))
        val h = harness(fakeSpaces(rooms), rooms)
        awaitSpaces(h.controller)

        h.controller.toggleHidden(textRoom)
        withContext(Dispatchers.Default) {
            withTimeout(10.seconds) { h.controller.spaces.first { it.single().rooms.single().hidden } }
        }
        h.controller.toggleHidden(textRoom)
        withContext(Dispatchers.Default) {
            withTimeout(10.seconds) { h.controller.spaces.first { !it.single().rooms.single().hidden } }
        }
        assertTrue(h.prefs.prefs.value.hiddenRooms.isEmpty())
    }

    @Test
    fun toggleMuted_writesTheRoomIntoTheMutedPrefs() = runTest {
        val rooms = listOf(linked(roomView(textRoom, "general")))
        val h = harness(fakeSpaces(rooms), rooms)
        awaitSpaces(h.controller)

        h.controller.toggleMuted(textRoom)
        withContext(Dispatchers.Default) {
            withTimeout(10.seconds) { h.controller.spaces.first { it.single().rooms.single().item.muted } }
        }
        assertEquals(listOf(roomKey(textRoom)), h.prefs.prefs.value.mutedRooms)
    }

    @Test
    fun acceptOffer_published_callsTheServiceAndToastsSuccess() = runTest {
        val h = harness(fakeSpaces(emptyList(), listOf(offer())), emptyList())

        h.controller.acceptOffer(offer())
        awaitToast(h)

        assertEquals(listOf(spaceId to inviter), h.spaces.accepted)
        assertEquals(ToastKind.Success, h.toasts.value.single().second)
    }

    @Test
    fun acceptOffer_alreadyJoining_callsNothing() = runTest {
        val joining = offer().copy(joining = true)
        val h = harness(fakeSpaces(emptyList(), listOf(joining)), emptyList())

        h.controller.acceptOffer(joining)
        awaitIdle(h.controller)

        assertTrue(h.spaces.accepted.isEmpty())
        assertTrue(h.toasts.value.isEmpty())
    }

    @Test
    fun acceptOffer_refused_toastsTheRefusalText() = runTest {
        val spaces = fakeSpaces(emptyList(), listOf(offer()))
        spaces.acceptOutcome = SpaceEventOutcome.Refused(SpaceEventRefusal.OfferNotFound)
        val h = harness(spaces, emptyList())

        h.controller.acceptOffer(offer())
        awaitToast(h)

        assertEquals(RefusalText.space(SpaceEventRefusal.OfferNotFound) to ToastKind.Error, h.toasts.value.single())
    }

    @Test
    fun dismissOffer_callsTheServiceWithoutAToast() = runTest {
        val h = harness(fakeSpaces(emptyList(), listOf(offer())), emptyList())

        h.controller.dismissOffer(offer())
        awaitIdle(h.controller)

        assertEquals(listOf(spaceId to inviter), h.spaces.dismissed)
        assertTrue(h.toasts.value.isEmpty())
    }

    @Test
    fun createSpace_created_reportsItsId() = runTest {
        val created = SpaceId(RoomId(Uuid.random()))
        val spaces = fakeSpaces(emptyList())
        spaces.createSpaceResult = CreateSpaceResult.Created(created)
        val h = harness(spaces, emptyList())
        var reported: SpaceId? = null

        h.controller.createSpace("Club") { reported = it }
        awaitIdle(h.controller)

        assertEquals(created, reported)
        assertEquals(listOf("Club"), spaces.createdSpaces)
    }

    @Test
    fun createSpace_refused_toastsAndReportsNothing() = runTest {
        val spaces = fakeSpaces(emptyList())
        spaces.createSpaceResult = CreateSpaceResult.Refused(SpaceEventRefusal.InvalidName)
        val h = harness(spaces, emptyList())
        var reported = false

        h.controller.createSpace(" ") { reported = true }
        awaitToast(h)

        assertFalse(reported)
        assertEquals(RefusalText.space(SpaceEventRefusal.InvalidName) to ToastKind.Error, h.toasts.value.single())
    }

    @Test
    fun createRoom_passesNameTypeAndBitsAndReportsTheRoom() = runTest {
        val created = RoomId(Uuid.random())
        val spaces = fakeSpaces(emptyList())
        spaces.createRoomResult = CreateSpaceRoomResult.Created(created)
        val h = harness(spaces, emptyList())
        var reported: RoomId? = null
        val bits = setOf(AccessBit.READ, AccessBit.WRITE)

        h.controller.createRoom(spaceId, "lounge", RoomType.VOICE_CHANNEL, bits) { reported = it }
        awaitIdle(h.controller)

        assertEquals(created, reported)
        val request = spaces.createdRooms.single()
        assertEquals("lounge", request.name)
        assertEquals(RoomType.VOICE_CHANNEL, request.type)
        assertEquals(bits, request.bits)
    }

    @Test
    fun createRoom_refused_toastsTheRefusalText() = runTest {
        val spaces = fakeSpaces(emptyList())
        spaces.createRoomResult = CreateSpaceRoomResult.Refused(SpaceEventRefusal.NotAdmin)
        val h = harness(spaces, emptyList())

        h.controller.createRoom(spaceId, "x", RoomType.TEXT_CHANNEL, emptySet()) { }
        awaitToast(h)

        assertEquals(RefusalText.space(SpaceEventRefusal.NotAdmin) to ToastKind.Error, h.toasts.value.single())
    }

    private fun spaceKey() = roomKey(spaceId.roomId)

    private suspend fun awaitRail(controller: SpacesController, accept: (SpaceRail) -> Boolean) {
        withContext(Dispatchers.Default) { withTimeout(10.seconds) { controller.rail.first(accept) } }
    }

    @Test
    fun rail_newSpace_isAppendedToTheSavedOrder() = runTest {
        val h = harness(fakeSpaces(emptyList()), emptyList())

        awaitRail(h.controller) { it.keys == listOf(spaceKey()) }
    }

    @Test
    fun rail_savedOrderOfGoneSpaces_isDropped() = runTest {
        val h = harness(fakeSpaces(emptyList()), emptyList())
        h.prefs.update { it.copy(spaceRail = SpaceRail(listOf(SpaceRailEntry.Space("gone")))) }

        awaitRail(h.controller) { it.keys == listOf(spaceKey()) }
    }

    @Test
    fun moveSpace_intoANewSlot_isSavedInThePrefs() = runTest {
        val h = harness(fakeSpaces(emptyList()), emptyList())
        awaitRail(h.controller) { it.keys.isNotEmpty() }

        h.controller.moveSpace(spaceKey(), RailSlot(null, 0))

        assertEquals(listOf(spaceKey()), h.prefs.prefs.value.spaceRail.keys)
    }

    @Test
    fun stack_twoSpaces_makeAFolderThatToggles() = runTest {
        val other = SpaceId(RoomId(Uuid.random()))
        val spaces = FakeSpaces(listOf(spaceDetails(emptyList()), spaceDetails(emptyList()).copy(spaceId = other)))
        val h = harness(spaces, emptyList())
        awaitRail(h.controller) { it.keys.size == 2 }

        h.controller.stack(spaceKey(), roomKey(other.roomId))
        val folder = h.prefs.prefs.value.spaceRail.entries.single() as SpaceRailEntry.Folder
        assertFalse(folder.expanded)
        h.controller.toggleFolder(folder.id)

        assertTrue((h.prefs.prefs.value.spaceRail.entries.single() as SpaceRailEntry.Folder).expanded)
    }

    @Test
    fun updateSpace_published_sendsTrimmedNameAndDescription() = runTest {
        val spaces = fakeSpaces(emptyList())
        val h = harness(spaces, emptyList())
        var done = false

        h.controller.updateSpace(spaceId, " Club ", " Chess night ") { done = true }
        awaitIdle(h.controller)

        assertEquals(
            listOf(mapOf<String, String?>("name" to "Club", "description" to "Chess night")),
            spaces.metadataSets
        )
        assertTrue(done)
    }

    @Test
    fun updateSpace_blankDescription_removesTheEntry() = runTest {
        val spaces = fakeSpaces(emptyList())
        val h = harness(spaces, emptyList())

        h.controller.updateSpace(spaceId, "Club", "  ") { }
        awaitIdle(h.controller)

        assertEquals(listOf(mapOf<String, String?>("name" to "Club", "description" to null)), spaces.metadataSets)
    }

    @Test
    fun updateSpace_refused_toastsTheRefusalText() = runTest {
        val spaces = fakeSpaces(emptyList())
        spaces.metadataOutcome = SpaceEventOutcome.Refused(SpaceEventRefusal.InvalidName)
        val h = harness(spaces, emptyList())
        var done = false

        h.controller.updateSpace(spaceId, "x", "") { done = true }
        awaitToast(h)

        assertFalse(done)
        assertEquals(RefusalText.space(SpaceEventRefusal.InvalidName) to ToastKind.Error, h.toasts.value.single())
    }

    private val bob = AccountId("bob")
    private val carol = AccountId("carol")
    private val local = AccountId("local")

    private fun account(id: AccountId) = AccountView(
        accountId = id,
        displayName = id.id,
        role = AccountRole.MEMBER,
        status = IdentityStatus.ACTIVE,
        isLocal = id == local,
        availability = AccountAvailability(AvailabilityLabel.entries.first(), null),
        devices = emptyList(),
    )

    private fun member(id: AccountId, status: RoomMemberStatus) = SpaceMemberView(id, RoomMemberRole.MEMBER, status)

    private fun item(
        localRole: RoomMemberRole = RoomMemberRole.ADMIN,
        joinPolicy: JoinPolicy = JoinPolicy.CLOSED,
        archived: Boolean = false,
        members: List<SpaceMemberView> = emptyList(),
    ) = SpaceListItem(spaceDetails(emptyList(), archived, localRole, joinPolicy, members), emptyList())

    @Test
    fun canInvite_adminOfClosedSpace_isTrue() {
        assertTrue(item(localRole = RoomMemberRole.ADMIN, joinPolicy = JoinPolicy.CLOSED).canInvite)
    }

    @Test
    fun canInvite_memberOfClosedSpace_isFalse() {
        assertFalse(item(localRole = RoomMemberRole.MEMBER, joinPolicy = JoinPolicy.CLOSED).canInvite)
    }

    @Test
    fun canInvite_memberOfOpenSpace_isTrue() {
        assertTrue(item(localRole = RoomMemberRole.MEMBER, joinPolicy = JoinPolicy.OPEN).canInvite)
    }

    @Test
    fun canInvite_archivedSpace_isFalse() {
        assertFalse(item(localRole = RoomMemberRole.OWNER, archived = true).canInvite)
    }

    @Test
    fun inviteCandidates_admin_skipsSelfMembersAndBannedButKeepsInvited() {
        val members = listOf(
            member(bob, RoomMemberStatus.ACTIVE),
            member(carol, RoomMemberStatus.BANNED),
            member(inviter, RoomMemberStatus.INVITED),
        )
        val accounts = listOf(local, bob, carol, inviter, AccountId("dave")).map { account(it) }

        val candidates = item(members = members).inviteCandidates(accounts, local)

        assertEquals(listOf(inviter, AccountId("dave")), candidates.map { it.accountId })
    }

    @Test
    fun inviteCandidates_memberSharing_skipsInvitedToo() {
        val members = listOf(member(inviter, RoomMemberStatus.INVITED), member(bob, RoomMemberStatus.REMOVED))
        val space = item(localRole = RoomMemberRole.MEMBER, joinPolicy = JoinPolicy.OPEN, members = members)

        val candidates = space.inviteCandidates(listOf(inviter, bob).map { account(it) }, local)

        assertEquals(listOf(bob), candidates.map { it.accountId })
    }

    @Test
    fun invite_admin_invitesEachTargetAndToastsTheCount() = runTest {
        val spaces = fakeSpaces(emptyList())
        val h = harness(spaces, emptyList())
        var done = false

        h.controller.invite(item(), setOf(bob, carol)) { done = true }
        awaitToast(h)

        assertEquals(setOf(bob, carol), spaces.invited.toSet())
        assertTrue(spaces.shared.isEmpty())
        assertEquals(ToastKind.Success, h.toasts.value.single().second)
        assertTrue(done)
    }

    @Test
    fun invite_memberOfOpenSpace_sharesOffers() = runTest {
        val spaces = fakeSpaces(emptyList())
        val h = harness(spaces, emptyList())

        h.controller.invite(item(localRole = RoomMemberRole.MEMBER, joinPolicy = JoinPolicy.OPEN), setOf(bob)) { }
        awaitToast(h)

        assertEquals(listOf(bob), spaces.shared)
        assertTrue(spaces.invited.isEmpty())
    }

    @Test
    fun invite_refused_toastsTheRefusalTextOnly() = runTest {
        val spaces = fakeSpaces(emptyList())
        spaces.inviteOutcome = SpaceEventOutcome.Refused(SpaceEventRefusal.TargetNotEligible)
        val h = harness(spaces, emptyList())

        h.controller.invite(item(), setOf(bob)) { }
        awaitToast(h)
        awaitIdle(h.controller)

        assertEquals(listOf(RefusalText.space(SpaceEventRefusal.TargetNotEligible) to ToastKind.Error), h.toasts.value)
    }

    @Test
    fun roomAccess_withoutBits_isReadOnly() {
        assertEquals(
            RoomAccess(canWrite = false, canReact = false, canPin = false, archived = false),
            roomAccess(setOf(AccessBit.READ), archived = false)
        )
    }

    @Test
    fun roomAccess_withAllBits_allowsEverythingUntilArchived() {
        val bits = AccessBit.entries.toSet()
        assertTrue(roomAccess(bits, archived = false).let { it.canWrite && it.canReact && it.canPin })
        assertEquals(RoomAccess(false, false, false, archived = true), roomAccess(bits, archived = true))
    }
}
