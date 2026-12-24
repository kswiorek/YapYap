@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package org.yapyap.gui.state

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import org.yapyap.config.AvailableUpdate
import org.yapyap.gui.copy.RefusalText
import org.yapyap.gui.media.ProfileImageKind
import org.yapyap.gui.platform.LocalFile
import org.yapyap.gui.prefs.RailSlot
import org.yapyap.gui.prefs.SpaceRail
import org.yapyap.gui.prefs.SpaceRailEntry
import org.yapyap.gui.prefs.UiPreferencesController
import org.yapyap.gui.session.ToastKind
import org.yapyap.media.Media
import org.yapyap.orchestrator.file.FileSource
import org.yapyap.orchestrator.runtime.CreateResult
import org.yapyap.orchestrator.runtime.OrchestratorRuntime
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.account.AccountService
import org.yapyap.orchestrator.runtime.account.ImageRefusal
import org.yapyap.orchestrator.runtime.account.ProfileImageChange
import org.yapyap.orchestrator.runtime.admin.AdminService
import org.yapyap.orchestrator.runtime.call.CallService
import org.yapyap.orchestrator.runtime.config.ConfigService
import org.yapyap.orchestrator.runtime.file.FileTransferService
import org.yapyap.orchestrator.runtime.friend.FriendService
import org.yapyap.orchestrator.runtime.hosting.HostingService
import org.yapyap.orchestrator.runtime.identity.AccountAvailability
import org.yapyap.orchestrator.runtime.identity.AccountProfile
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.orchestrator.runtime.identity.AvailabilityLabel
import org.yapyap.orchestrator.runtime.identity.IdentityService
import org.yapyap.orchestrator.runtime.identity.ProfileImage
import org.yapyap.orchestrator.runtime.message.MessagingService
import org.yapyap.orchestrator.runtime.message.PickedFile
import org.yapyap.orchestrator.runtime.onboarding.OnboardingService
import org.yapyap.orchestrator.runtime.push.PushService
import org.yapyap.orchestrator.runtime.room.RoomDetails
import org.yapyap.orchestrator.runtime.room.RoomService
import org.yapyap.orchestrator.runtime.space.SpaceDetails
import org.yapyap.orchestrator.runtime.space.SpaceEventRefusal
import org.yapyap.orchestrator.runtime.space.SpaceMediaKeys
import org.yapyap.orchestrator.runtime.space.SpaceMemberView
import org.yapyap.orchestrator.runtime.space.SpaceOfferView
import org.yapyap.orchestrator.runtime.space.SpaceRoleView
import org.yapyap.orchestrator.runtime.space.SpaceRoomView
import org.yapyap.orchestrator.runtime.space.SpaceService
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.AccountRole
import org.yapyap.protocol.FileId
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.JoinPolicy
import org.yapyap.protocol.RoleId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId
import org.yapyap.routing.router.NodeActivity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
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

    private class RoomSpec(
        val id: RoomId,
        val name: String,
        val type: RoomType,
        val bits: Set<AccessBit>,
        val archived: Boolean,
    )

    private fun roomSpec(
        id: RoomId,
        name: String,
        type: RoomType = RoomType.TEXT_CHANNEL,
        bits: Set<AccessBit> = setOf(AccessBit.READ, AccessBit.WRITE, AccessBit.REACT),
        archived: Boolean = false,
    ) = RoomSpec(id, name, type, bits, archived)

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
        roles = emptyList(),
        metadata = emptyMap(),
        media = emptyMap(),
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
        override val handovers = MutableStateFlow<Set<SpaceId>>(emptySet())
        var acceptOutcome: Outcome<SpaceEventRefusal> = Outcome.Published
        var createSpaceResult: CreateResult<SpaceId, SpaceEventRefusal> =
            CreateResult.Created(SpaceId(RoomId(Uuid.random())))
        var createRoomResult: CreateResult<RoomId, SpaceEventRefusal> = CreateResult.Created(RoomId(Uuid.random()))
        val accepted = mutableListOf<Pair<SpaceId, AccountId>>()
        val dismissed = mutableListOf<Pair<SpaceId, AccountId>>()
        val createdSpaces = mutableListOf<String>()
        var metadataOutcome: Outcome<SpaceEventRefusal> = Outcome.Published
        val metadataSets = mutableListOf<Map<String, String?>>()
        val createdRooms = mutableListOf<CreatedRoom>()

        class CreatedRoom(val name: String, val type: RoomType, val bits: Set<AccessBit>)

        override suspend fun createSpace(
            name: String,
            invites: Set<AccountId>
        ): CreateResult<SpaceId, SpaceEventRefusal> {
            createdSpaces += name
            return createSpaceResult
        }

        override suspend fun createRoom(
            spaceId: SpaceId,
            name: String,
            type: RoomType,
            defaultRoleBits: Set<AccessBit>,
        ): CreateResult<RoomId, SpaceEventRefusal> {
            createdRooms += CreatedRoom(name, type, defaultRoleBits)
            return createRoomResult
        }

        override suspend fun acceptOffer(spaceId: SpaceId, inviter: AccountId): Outcome<SpaceEventRefusal> {
            accepted += spaceId to inviter
            return acceptOutcome
        }

        override suspend fun dismissOffer(spaceId: SpaceId, inviter: AccountId) {
            dismissed += spaceId to inviter
        }

        var roleOutcome: Outcome<SpaceEventRefusal> = Outcome.Published
        var createRoleResult: CreateResult<RoleId, SpaceEventRefusal> = CreateResult.Created(RoleId(Uuid.random()))
        val accessSets = mutableListOf<Triple<RoomId, RoleId, Set<AccessBit>>>()
        val createdRoles = mutableListOf<Map<String, String>>()
        val roleMetadataSets = mutableListOf<Pair<RoleId, Map<String, String?>>>()
        val assigned = mutableListOf<Pair<AccountId, RoleId>>()
        val unassigned = mutableListOf<Pair<AccountId, RoleId>>()
        val deletedRoles = mutableListOf<RoleId>()

        /** The names of the role and space writes in the order they arrived. */
        val calls = mutableListOf<String>()

        /** While set, [setSpaceMetadata] waits for it. */
        var metadataGate: CompletableDeferred<Unit>? = null

        override suspend fun setRoleAccess(
            spaceId: SpaceId,
            roomId: RoomId,
            roleId: RoleId,
            bits: Set<AccessBit>,
        ): Outcome<SpaceEventRefusal> {
            calls += "access"
            accessSets += Triple(roomId, roleId, bits)
            return roleOutcome
        }

        override suspend fun createRole(
            spaceId: SpaceId,
            fields: Map<String, String>
        ): CreateResult<RoleId, SpaceEventRefusal> {
            calls += "create"
            createdRoles += fields
            return createRoleResult
        }

        override suspend fun setRoleMetadata(
            spaceId: SpaceId,
            roleId: RoleId,
            fields: Map<String, String?>,
        ): Outcome<SpaceEventRefusal> {
            calls += "metadata"
            roleMetadataSets += roleId to fields
            return roleOutcome
        }

        override suspend fun assignRole(
            spaceId: SpaceId,
            target: AccountId,
            roleId: RoleId
        ): Outcome<SpaceEventRefusal> {
            calls += "assign"
            assigned += target to roleId
            return roleOutcome
        }

        override suspend fun unassignRole(
            spaceId: SpaceId,
            target: AccountId,
            roleId: RoleId
        ): Outcome<SpaceEventRefusal> {
            calls += "unassign"
            unassigned += target to roleId
            return roleOutcome
        }

        override suspend fun deleteRole(spaceId: SpaceId, roleId: RoleId): Outcome<SpaceEventRefusal> {
            calls += "delete"
            deletedRoles += roleId
            return roleOutcome
        }

        var roomOutcome: Outcome<SpaceEventRefusal> = Outcome.Published
        val roomMetadataSets = mutableListOf<Pair<RoomId, Map<String, String?>>>()
        val roomArchives = mutableListOf<Pair<RoomId, Boolean>>()

        override suspend fun setRoomArchived(
            spaceId: SpaceId,
            roomId: RoomId,
            archived: Boolean
        ): Outcome<SpaceEventRefusal> {
            roomArchives += roomId to archived
            return roomOutcome
        }

        val policies = mutableListOf<JoinPolicy>()

        override suspend fun setJoinPolicy(spaceId: SpaceId, policy: JoinPolicy): Outcome<SpaceEventRefusal> {
            calls += "policy"
            policies += policy
            return policyOutcome
        }

        var policyOutcome: Outcome<SpaceEventRefusal> = Outcome.Published
        override suspend fun setSpaceMetadata(
            spaceId: SpaceId,
            fields: Map<String, String?>
        ): Outcome<SpaceEventRefusal> {
            calls += "space"
            metadataSets += fields
            metadataGate?.await()
            return metadataOutcome
        }

        val mediaSets = mutableListOf<Map<String, ProfileImageChange>>()
        var mediaOutcome: Outcome<SpaceEventRefusal> = Outcome.Published

        override suspend fun setSpaceMedia(
            spaceId: SpaceId,
            changes: Map<String, ProfileImageChange>
        ): Outcome<SpaceEventRefusal> {
            calls += "media"
            mediaSets += changes
            return mediaOutcome
        }

        override suspend fun setRoomMetadata(
            spaceId: SpaceId,
            roomId: RoomId,
            fields: Map<String, String?>,
        ): Outcome<SpaceEventRefusal> {
            roomMetadataSets += roomId to fields
            return roomOutcome
        }

        /** What each membership call was asked, as "name:account" (or "name"), in order. */
        val memberCalls = mutableListOf<String>()
        var memberOutcome: Outcome<SpaceEventRefusal> = Outcome.Published
        val leaves = mutableListOf<AccountId?>()

        override suspend fun archiveSpace(spaceId: SpaceId): Outcome<SpaceEventRefusal> = recorded("archive")
        override suspend fun unarchiveSpace(spaceId: SpaceId): Outcome<SpaceEventRefusal> = recorded("unarchive")

        private fun recorded(call: String, target: AccountId? = null): Outcome<SpaceEventRefusal> {
            memberCalls += if (target == null) call else "$call:${target.id}"
            return memberOutcome
        }

        var inviteOutcome: Outcome<SpaceEventRefusal> = Outcome.Published
        val invited = mutableListOf<AccountId>()
        val shared = mutableListOf<AccountId>()

        override suspend fun invite(spaceId: SpaceId, target: AccountId): Outcome<SpaceEventRefusal> {
            invited += target
            return inviteOutcome
        }

        override suspend fun shareOffer(spaceId: SpaceId, target: AccountId): Outcome<SpaceEventRefusal> {
            shared += target
            return inviteOutcome
        }

        override suspend fun leave(spaceId: SpaceId, successor: AccountId?): Outcome<SpaceEventRefusal> {
            leaves += successor
            return memberOutcome
        }

        override suspend fun kick(spaceId: SpaceId, target: AccountId) = recorded("kick", target)
        override suspend fun ban(spaceId: SpaceId, target: AccountId) = recorded("ban", target)
        override suspend fun unban(spaceId: SpaceId, target: AccountId) = recorded("unban", target)
        override suspend fun withdrawInvite(spaceId: SpaceId, target: AccountId) = recorded("withdraw", target)
        override suspend fun grantAdmin(spaceId: SpaceId, target: AccountId) = recorded("grantAdmin", target)
        override suspend fun revokeAdmin(spaceId: SpaceId, target: AccountId) = recorded("revokeAdmin", target)
    }

    private class NoIdentity : IdentityService {
        override val accounts = MutableStateFlow<List<AccountView>>(emptyList())
        override val localAccount = MutableStateFlow<AccountView?>(null)
        override suspend fun account(accountId: AccountId): AccountView? = null
        override suspend fun profile(accountId: AccountId): AccountProfile? = null
        override val profileChanges: Flow<AccountId> = emptyFlow()
    }

    /** The picker and the image preparation, driven by the test: [prepared] null means the file cannot be read. */
    private class ImageDoubles {
        val file = LocalFile("a.png", "image/png", 10, FileSource.LocalPath(Path("/tmp/a.png")))
        var picked: LocalFile? = file
        var prepared: PickedFile? =
            PickedFile("a.jpg", "image/jpeg", FileSource.LocalPath(Path("/tmp/prepared.jpg")), keepCopy = true)
        val prepareKinds = mutableListOf<ProfileImageKind>()
        val discarded = mutableListOf<PickedFile>()
    }

    private class Harness(
        val images: ImageDoubles,
        val spaces: FakeSpaces,
        val controller: SpacesController,
        val prefs: UiPreferencesController,
        val items: MutableStateFlow<List<RoomListItem>>,
        val toasts: MutableStateFlow<List<Pair<String, ToastKind>>>,
    )

    private fun TestScope.harness(spaces: FakeSpaces, rooms: List<RoomView>): Harness {
        val prefs = UiPreferencesController(backgroundScope, { null }, { }, { })
        val toasts = MutableStateFlow<List<Pair<String, ToastKind>>>(emptyList())
        val runtime = object : OrchestratorRuntime {
            override val messaging: MessagingService get() = error(UNUSED)
            override val identity = NoIdentity()
            override val rooms: RoomService get() = error(UNUSED)
            override val spaces = spaces
            override val friends: FriendService get() = error(UNUSED)
            override val config: ConfigService get() = error(UNUSED)
            override val onboarding: OnboardingService get() = error(UNUSED)
            override val files: FileTransferService get() = error(UNUSED)
            override val admin: AdminService get() = error(UNUSED)
            override val account: AccountService get() = error(UNUSED)
            override val calls: CallService get() = error(UNUSED)
            override val media: Media get() = error(UNUSED)
            override val push: PushService get() = error(UNUSED)
            override val hosting: HostingService get() = error(UNUSED)
            override val updates: StateFlow<AvailableUpdate?> get() = error(UNUSED)
            override val activity: StateFlow<NodeActivity> get() = error(UNUSED)
        }
        val items = MutableStateFlow(rooms.map { it.item })
        val images = ImageDoubles()
        val controller = SpacesController(
            backgroundScope, runtime, prefs, items,
            pickImage = { images.picked },
            prepareImage = { _, kind ->
                images.prepareKinds += kind
                images.prepared
            },
            discardImage = { images.discarded += it },
        ) { text, kind -> toasts.value += text to kind }
        return Harness(images, spaces, controller, prefs, items, toasts)
    }

    private class RoomView(val view: SpaceRoomView, val item: RoomListItem)

    private fun linked(spec: RoomSpec) = RoomView(
        SpaceRoomView(spec.id, emptyMap()),
        RoomListItem(
            details = RoomDetails(
                spec.id,
                spec.name,
                spec.type,
                spaceId = spaceId,
                archived = spec.archived,
                members = emptyList(),
                accessBits = spec.bits,
                hasNewerContent = false,
                directAccount = null,
                ownContent = false,
                othersContent = false,
                ownStart = false,
            ),
            preview = null,
            pinned = false,
            muted = false,
            hidden = false,
            unread = false,
            mentionDot = false,
            title = spec.name,
            placement = RoomPlacement.MAIN,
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

    private suspend fun awaitHandingOver(controller: SpacesController, expected: Boolean) {
        withContext(Dispatchers.Default) { withTimeout(10.seconds) { controller.handingOver.first { it == expected } } }
    }

    private suspend fun awaitToast(h: Harness) {
        withContext(Dispatchers.Default) { withTimeout(10.seconds) { h.toasts.first { it.isNotEmpty() } } }
    }

    private suspend fun awaitIdle(controller: SpacesController) {
        withContext(Dispatchers.Default) { withTimeout(10.seconds) { controller.busy.first { !it } } }
    }

    @Test
    fun handingOver_pendingHandover_isShownUntilItIsAcknowledged() = runTest {
        val spaces = fakeSpaces(emptyList())
        val h = harness(spaces, emptyList())
        assertFalse(h.controller.handingOver.value)

        spaces.handovers.value = setOf(spaceId)
        awaitHandingOver(h.controller, expected = true)

        spaces.handovers.value = emptySet()
        awaitHandingOver(h.controller, expected = false)
    }

    @Test
    fun spaces_linkedRooms_areListedUnderTheirSpaceWithTheirType() = runTest {
        val rooms = listOf(
            linked(roomSpec(textRoom, "general")),
            linked(roomSpec(voiceRoom, "lounge", RoomType.VOICE_CHANNEL)),
        )
        val h = harness(fakeSpaces(rooms), rooms)
        awaitSpaces(h.controller)

        val space = h.controller.spaces.value.single()
        assertEquals("Club", space.details.name)
        assertEquals(listOf("general", "lounge"), space.rooms.map { it.title })
        assertEquals(
            listOf(RoomType.TEXT_CHANNEL, RoomType.VOICE_CHANNEL),
            space.rooms.map { it.details.type },
        )
        assertTrue(space.canCreateRooms)
    }

    @Test
    fun spaces_roomBits_decideTheAccess() = runTest {
        val rooms = listOf(linked(roomSpec(textRoom, "general", bits = setOf(AccessBit.READ, AccessBit.REACT))))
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
            linked(roomSpec(textRoom, "old", bits = AccessBit.entries.toSet(), archived = true)),
        )
        val h = harness(fakeSpaces(rooms), rooms)
        awaitSpaces(h.controller)

        assertEquals(
            RoomAccess(canWrite = false, canReact = false, canPin = false, archived = true),
            h.controller.spaces.value.single().rooms.single().access,
        )
    }

    @Test
    fun spaces_roomArchivedByItsSpace_readsOnlyAndIsNotMaskedAgainByTheSpace() = runTest {
        val rooms = listOf(linked(roomSpec(textRoom, "general", archived = true)))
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
    fun spaces_archivedSpaceWithUnarchivedRoomView_leavesTheRoomAccessToTheCore() = runTest {
        val rooms = listOf(linked(roomSpec(textRoom, "general")))
        val spaces = FakeSpaces(listOf(spaceDetails(rooms.map { it.view }, archived = true)))
        val h = harness(spaces, rooms)
        awaitSpaces(h.controller)

        assertFalse(h.controller.spaces.value.single().rooms.single().access.archived)
    }

    @Test
    fun spaces_memberRole_cannotCreateRooms() = runTest {
        val rooms = listOf(linked(roomSpec(textRoom, "general")))
        val spaces = FakeSpaces(
            listOf(spaceDetails(rooms.map { it.view }, localRole = RoomMemberRole.MEMBER)),
        )
        val h = harness(spaces, rooms)
        awaitSpaces(h.controller)

        assertFalse(h.controller.spaces.value.single().canCreateRooms)
    }

    @Test
    fun toggleHidden_writesTheRoomIntoTheHiddenPrefsAndAgainRemovesIt() = runTest {
        val rooms = listOf(linked(roomSpec(textRoom, "general")))
        val h = harness(fakeSpaces(rooms), rooms)

        h.controller.toggleHidden(textRoom)
        assertEquals(listOf(roomKey(textRoom)), h.prefs.prefs.value.hiddenRooms)
        h.controller.toggleHidden(textRoom)
        assertTrue(h.prefs.prefs.value.hiddenRooms.isEmpty())
    }

    @Test
    fun toggleMuted_writesTheRoomIntoTheMutedPrefs() = runTest {
        val rooms = listOf(linked(roomSpec(textRoom, "general")))
        val h = harness(fakeSpaces(rooms), rooms)

        h.controller.toggleMuted(textRoom)

        assertEquals(listOf(roomKey(textRoom)), h.prefs.prefs.value.mutedRooms)
    }

    @Test
    fun spaces_roomListChanges_regroupsTheRowsWithoutReadingTheCore() = runTest {
        val rooms = listOf(linked(roomSpec(textRoom, "general")))
        val h = harness(fakeSpaces(rooms), rooms)
        awaitSpaces(h.controller)

        h.items.value = h.items.value.map { it.copy(title = "renamed") }
        runCurrent()

        assertEquals(listOf("renamed"), h.controller.spaces.value.single().rooms.map { it.title })
    }

    @Test
    fun spaces_roomNotInTheRoomList_isNotShownInItsSpace() = runTest {
        val rooms = listOf(linked(roomSpec(textRoom, "general")), linked(roomSpec(voiceRoom, "lounge")))
        val h = harness(fakeSpaces(rooms), rooms)
        h.items.value = h.items.value.filter { it.details.roomId == textRoom }
        runCurrent()

        assertEquals(listOf(textRoom), h.controller.spaces.value.single().rooms.map { it.details.roomId })
    }

    @Test
    fun spaces_rowsOfTheSpaceFollowTheSpacesRoomOrder() = runTest {
        val rooms = listOf(linked(roomSpec(voiceRoom, "lounge")), linked(roomSpec(textRoom, "general")))
        val h = harness(fakeSpaces(rooms), rooms)
        h.items.value = h.items.value.reversed()
        runCurrent()

        assertEquals(listOf(voiceRoom, textRoom), h.controller.spaces.value.single().rooms.map { it.details.roomId })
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
        spaces.acceptOutcome = Outcome.Refused(SpaceEventRefusal.OfferNotFound)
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
        spaces.createSpaceResult = CreateResult.Created(created)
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
        spaces.createSpaceResult = CreateResult.Refused(SpaceEventRefusal.InvalidName)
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
        spaces.createRoomResult = CreateResult.Created(created)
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
        spaces.createRoomResult = CreateResult.Refused(SpaceEventRefusal.NotAdmin)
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

    private val defaultRole = RoleId(Uuid.random())

    private fun customRole(
        order: String?,
        bits: Map<RoomId, Set<AccessBit>> = emptyMap(),
        id: RoleId = RoleId(Uuid.random()),
    ) = SpaceRoleView(id, if (order == null) emptyMap() else mapOf(SpaceMetadataKeys.ORDER to order), bits)

    private val all = setOf(AccessBit.READ, AccessBit.WRITE, AccessBit.REACT, AccessBit.PIN)

    /** A space with one text room, an `ACTIVE` member holding every custom role, and the given custom roles. */
    private fun rolesDetails(vararg custom: SpaceRoleView) =
        spaceDetails(listOf(SpaceRoomView(textRoom, emptyMap()))).copy(
        defaultRoleId = defaultRole,
        roles = listOf(SpaceRoleView(defaultRole, emptyMap(), mapOf(textRoom to all))) + custom,
        members = listOf(
            SpaceMemberView(
                bob,
                RoomMemberRole.MEMBER,
                RoomMemberStatus.ACTIVE,
                custom.map { it.roleId }.toSet()
            )
        ),
    )

    private suspend fun save(h: Harness, draft: SpaceDraft): Boolean = saveOrStop(h, draft) == null

    /** Saves [draft]; null when everything was written, else the rebased draft the stopped save handed back. */
    private suspend fun saveOrStop(h: Harness, draft: SpaceDraft): SpaceDraft? {
        var stopped: SpaceDraft? = null
        h.controller.saveSpace(draft, onSaved = {}, onStopped = { stopped = it })
        awaitIdle(h.controller)
        return stopped
    }

    @Test
    fun saveSpace_nothingChanged_writesNothingAndReportsSaved() = runTest {
        val spaces = fakeSpaces(emptyList())
        val h = harness(spaces, emptyList())

        val saved = save(h, SpaceDraft.of(rolesDetails(customRole("1"))))

        assertTrue(saved)
        assertTrue(spaces.calls.isEmpty())
    }

    @Test
    fun saveSpace_nameAndDescription_sendsOneTrimmedSpaceCall() = runTest {
        val spaces = fakeSpaces(emptyList())
        val h = harness(spaces, emptyList())
        val draft = SpaceDraft.of(rolesDetails()).withName(" Chess ").withDescription(" Night ")

        val saved = save(h, draft)

        assertTrue(saved)
        assertEquals(listOf(mapOf<String, String?>("name" to "Chess", "description" to "Night")), spaces.metadataSets)
        assertEquals(listOf("space"), spaces.calls)
    }

    private fun picture(name: String = "new.jpg") =
        PickedFile(name, "image/jpeg", FileSource.LocalPath(Path("/tmp/$name")), keepCopy = true)

    private fun withBanner(): SpaceDetails = rolesDetails().copy(
        media = mapOf(SpaceMediaKeys.BANNER to ProfileImage(FileId("b".repeat(64)), "image/png", 10L, null)),
    )

    @Test
    fun saveSpace_pictures_areWrittenAfterTheSpaceMetadataAndBeforeTheRoles() = runTest {
        val spaces = fakeSpaces(emptyList())
        val h = harness(spaces, emptyList())
        val replace = ProfileImageChange.Replace(picture())
        val draft = SpaceDraft.of(withBanner()).withName("Chess").withMedia(SpaceMediaKeys.ICON, replace)
            .withMedia(SpaceMediaKeys.BANNER, ProfileImageChange.Remove)
            .withNewRole(RoleId(Uuid.random()), "Mods")

        val saved = save(h, draft)

        assertTrue(saved)
        assertEquals(listOf("space", "media", "create"), spaces.calls.take(3))
        assertEquals(
            listOf(mapOf(SpaceMediaKeys.ICON to replace, SpaceMediaKeys.BANNER to ProfileImageChange.Remove)),
            spaces.mediaSets,
        )
    }

    @Test
    fun saveSpace_onlyPictures_writesNoMetadata() = runTest {
        val spaces = fakeSpaces(emptyList())
        val h = harness(spaces, emptyList())
        val draft = SpaceDraft.of(rolesDetails()).withMedia(SpaceMediaKeys.ICON, ProfileImageChange.Replace(picture()))

        save(h, draft)

        assertEquals(listOf("media"), spaces.calls)
    }

    @Test
    fun saveSpace_pictureRefused_stopsWithTheRestOfTheDraftStillToWrite() = runTest {
        val spaces = fakeSpaces(emptyList())
        spaces.mediaOutcome = Outcome.Refused(SpaceEventRefusal.Image(ImageRefusal.TooLarge))
        val h = harness(spaces, emptyList())
        val replace = ProfileImageChange.Replace(picture())
        val draft = SpaceDraft.of(rolesDetails()).withName("Chess").withMedia(SpaceMediaKeys.ICON, replace)

        val stopped = saveOrStop(h, draft)

        assertEquals(listOf("space", "media"), spaces.calls)
        assertEquals(mapOf(SpaceMediaKeys.ICON to replace), stopped?.media)
        assertEquals("Chess", stopped?.baseline?.name)
    }

    @Test
    fun saveSpace_laterWriteStops_doesNotWriteTheWrittenPicturesAgain() = runTest {
        val spaces = fakeSpaces(emptyList())
        spaces.roleOutcome = Outcome.Refused(SpaceEventRefusal.NotAdmin)
        val h = harness(spaces, emptyList())
        val role = customRole("1")
        val draft = SpaceDraft.of(rolesDetails(role))
            .withMedia(SpaceMediaKeys.ICON, ProfileImageChange.Replace(picture()))
            .renamed(role.roleId, "Renamed")

        val stopped = saveOrStop(h, draft)

        assertEquals(emptyMap(), stopped?.media)
        assertEquals(true, stopped?.diff()?.media?.isEmpty())
    }

    @Test
    fun chooseImage_readableFile_handsOverThePreparedCopyForTheKind() = runTest {
        val h = harness(fakeSpaces(emptyList()), emptyList())
        var chosen: PickedFile? = null

        h.controller.chooseImage(ProfileImageKind.Avatar) { chosen = it }
        runCurrent()

        assertEquals(h.images.prepared, chosen)
        assertEquals(listOf(ProfileImageKind.Avatar), h.images.prepareKinds)
    }

    @Test
    fun chooseImage_unreadableFile_toastsAndChoosesNothing() = runTest {
        val h = harness(fakeSpaces(emptyList()), emptyList())
        h.images.prepared = null
        var chosen: PickedFile? = null

        h.controller.chooseImage(ProfileImageKind.Background) { chosen = it }
        awaitToast(h)

        assertEquals(null, chosen)
        assertEquals(ToastKind.Error, h.toasts.value.single().second)
    }

    @Test
    fun chooseImage_pickerCancelled_doesNothing() = runTest {
        val h = harness(fakeSpaces(emptyList()), emptyList())
        h.images.picked = null

        h.controller.chooseImage(ProfileImageKind.Avatar) { error("nothing was chosen") }
        runCurrent()

        assertTrue(h.images.prepareKinds.isEmpty())
        assertTrue(h.toasts.value.isEmpty())
    }

    @Test
    fun discardImages_onlyReplacements_deleteTheirPreparedFiles() = runTest {
        val h = harness(fakeSpaces(emptyList()), emptyList())
        val file = picture()

        h.controller.discardImages(
            listOf(
                ProfileImageChange.Replace(file),
                ProfileImageChange.Remove,
                ProfileImageChange.Keep
            )
        )

        assertEquals(listOf(file), h.images.discarded)
    }

    @Test
    fun styleFolder_nameAndColour_areKeptInThePreferences() = runTest {
        val other = SpaceId(RoomId(Uuid.random()))
        val spaces = FakeSpaces(listOf(spaceDetails(emptyList()), spaceDetails(emptyList()).copy(spaceId = other)))
        val h = harness(spaces, emptyList())
        awaitRail(h.controller) { it.keys.size == 2 }
        h.controller.stack(spaceKey(), roomKey(other.roomId))
        val folder = h.prefs.prefs.value.spaceRail.entries.single() as SpaceRailEntry.Folder

        h.controller.styleFolder(folder.id, "Chess", "#3498DB")

        val styled = h.prefs.prefs.value.spaceRail.entries.single() as SpaceRailEntry.Folder
        assertEquals("Chess", styled.name)
        assertEquals("#3498DB", styled.colour)
    }

    @Test
    fun saveSpace_newRole_createsOnceThenUsesTheReturnedIdForAccessAndHolders() = runTest {
        val spaces = fakeSpaces(emptyList())
        val real = RoleId(Uuid.random())
        spaces.createRoleResult = CreateResult.Created(real)
        val h = harness(spaces, emptyList())
        val temporary = RoleId(Uuid.random())
        val draft = SpaceDraft.of(rolesDetails(customRole("V"))).withNewRole(temporary, " Mods ")
            .coloured(temporary, "#3498DB").withBit(temporary, textRoom, AccessBit.READ, true)
            .withHolder(temporary, bob, true)

        val saved = save(h, draft)

        assertTrue(saved)
        val fields = spaces.createdRoles.single()
        assertEquals("Mods", fields[SpaceMetadataKeys.NAME])
        assertEquals("#3498DB", fields[SpaceMetadataKeys.COLOUR])
        assertTrue(fields.getValue(SpaceMetadataKeys.ORDER) < "V")
        assertEquals(listOf(Triple(textRoom, real, setOf(AccessBit.READ))), spaces.accessSets)
        assertEquals(listOf(bob to real), spaces.assigned)
        assertTrue(spaces.roleMetadataSets.isEmpty())
    }

    @Test
    fun saveSpace_changedRole_sendsOneMetadataCallWithOnlyTheChangedKeys() = runTest {
        val spaces = fakeSpaces(emptyList())
        val h = harness(spaces, emptyList())
        val mods = customRole("1")
        val draft = SpaceDraft.of(rolesDetails(mods)).renamed(mods.roleId, "Mods")
            .coloured(mods.roleId, "#E74C3C").hoisted(mods.roleId, true)

        save(h, draft)

        val expected = mapOf<String, String?>(
            SpaceMetadataKeys.NAME to "Mods",
            SpaceMetadataKeys.COLOUR to "#E74C3C",
            SpaceMetadataKeys.HOIST to "true",
        )
        assertEquals(listOf(mods.roleId to expected), spaces.roleMetadataSets)
    }

    @Test
    fun saveSpace_movedRole_writesOnlyThatRolesOrderKey() = runTest {
        val spaces = fakeSpaces(emptyList())
        val h = harness(spaces, emptyList())
        val top = customRole("1")
        val middle = customRole("3")
        val bottom = customRole("5")
        val draft = SpaceDraft.of(rolesDetails(bottom, top, middle)).moved(top.roleId, up = false)

        save(h, draft)

        val (written, fields) = spaces.roleMetadataSets.single()
        val key = fields.getValue(SpaceMetadataKeys.ORDER)!!
        assertEquals(top.roleId, written)
        assertTrue("3" < key && key < "5")
    }

    @Test
    fun saveSpace_changedAccess_writesOnlyTheChangedPair() = runTest {
        val spaces = fakeSpaces(emptyList())
        val h = harness(spaces, emptyList())
        val mods = customRole("1", mapOf(textRoom to setOf(AccessBit.READ)))
        val draft = SpaceDraft.of(rolesDetails(mods)).withBit(mods.roleId, textRoom, AccessBit.PIN, true)

        save(h, draft)

        val bits = setOf(AccessBit.READ, AccessBit.PIN)
        assertEquals(listOf(Triple(textRoom, mods.roleId, bits)), spaces.accessSets)
        assertEquals(listOf("access"), spaces.calls)
    }

    @Test
    fun saveSpace_changedHolders_assignsAndUnassignsOnlyTheDifference() = runTest {
        val spaces = fakeSpaces(emptyList())
        val h = harness(spaces, emptyList())
        val mods = customRole("1")
        val draft = SpaceDraft.of(rolesDetails(mods)).withHolder(mods.roleId, bob, false)
            .withHolder(mods.roleId, carol, true)

        save(h, draft)

        assertEquals(listOf(bob to mods.roleId), spaces.unassigned)
        assertEquals(listOf(carol to mods.roleId), spaces.assigned)
    }

    @Test
    fun saveSpace_deletedRole_isDeletedWithoutItsOtherChanges() = runTest {
        val spaces = fakeSpaces(emptyList())
        val h = harness(spaces, emptyList())
        val mods = customRole("1")
        val draft = SpaceDraft.of(rolesDetails(mods)).renamed(mods.roleId, "x")
            .withBit(mods.roleId, textRoom, AccessBit.READ, true).withoutRole(mods.roleId)

        save(h, draft)

        assertEquals(listOf(mods.roleId), spaces.deletedRoles)
        assertEquals(listOf("delete"), spaces.calls)
    }

    @Test
    fun saveSpace_everyKindOfChange_isWrittenInTheDocumentedOrder() = runTest {
        val spaces = fakeSpaces(emptyList())
        val h = harness(spaces, emptyList())
        val kept = customRole("3")
        val doomed = customRole("5")
        val temporary = RoleId(Uuid.random())
        val draft = SpaceDraft.of(rolesDetails(kept, doomed)).withName("Chess")
            .withNewRole(temporary, "New").coloured(kept.roleId, "#E74C3C")
            .withBit(kept.roleId, textRoom, AccessBit.READ, true)
            .withHolder(kept.roleId, carol, true).withHolder(kept.roleId, bob, false)
            .withoutRole(doomed.roleId)

        save(h, draft)

        assertEquals(listOf("space", "create", "metadata", "access", "assign", "unassign", "delete"), spaces.calls)
    }

    @Test
    fun saveSpace_refusedWrite_stopsAndToastsTheRefusalText() = runTest {
        val spaces = fakeSpaces(emptyList())
        spaces.roleOutcome = Outcome.Refused(SpaceEventRefusal.NotAdmin)
        val h = harness(spaces, emptyList())
        val mods = customRole("1")
        val draft = SpaceDraft.of(rolesDetails(mods)).coloured(mods.roleId, "#E74C3C")
            .withBit(mods.roleId, textRoom, AccessBit.READ, true)

        val saved = save(h, draft)

        assertFalse(saved)
        assertEquals(listOf("metadata"), spaces.calls)
        assertEquals(RefusalText.space(SpaceEventRefusal.NotAdmin) to ToastKind.Error, h.toasts.value.single())
    }

    @Test
    fun saveSpace_refusedSpaceUpdate_writesNothingElse() = runTest {
        val spaces = fakeSpaces(emptyList())
        spaces.metadataOutcome = Outcome.Refused(SpaceEventRefusal.InvalidName)
        val h = harness(spaces, emptyList())
        val mods = customRole("1")
        val draft = SpaceDraft.of(rolesDetails(mods)).withName("x").coloured(mods.roleId, "#E74C3C")

        val saved = save(h, draft)

        assertFalse(saved)
        assertEquals(listOf("space"), spaces.calls)
        assertEquals(RefusalText.space(SpaceEventRefusal.InvalidName) to ToastKind.Error, h.toasts.value.single())
    }

    @Test
    fun saveSpace_refusedCreate_stopsBeforeAnyOtherWrite() = runTest {
        val spaces = fakeSpaces(emptyList())
        spaces.createRoleResult = CreateResult.Refused(SpaceEventRefusal.NotAdmin)
        val h = harness(spaces, emptyList())
        val mods = customRole("1")
        val draft = SpaceDraft.of(rolesDetails(mods)).withNewRole(RoleId(Uuid.random()), "New")
            .coloured(mods.roleId, "#E74C3C")

        val saved = save(h, draft)

        assertFalse(saved)
        assertEquals(listOf("create"), spaces.calls)
        assertEquals(RefusalText.space(SpaceEventRefusal.NotAdmin) to ToastKind.Error, h.toasts.value.single())
    }

    @Test
    fun saveSpace_stoppedAfterCreatingARole_savingAgainWritesOnlyTheRestUnderTheCreatedId() = runTest {
        val spaces = fakeSpaces(emptyList())
        val real = RoleId(Uuid.random())
        spaces.createRoleResult = CreateResult.Created(real)
        spaces.roleOutcome = Outcome.Refused(SpaceEventRefusal.NotAdmin)
        val h = harness(spaces, emptyList())
        val temporary = RoleId(Uuid.random())
        val draft = SpaceDraft.of(rolesDetails()).withName("Chess").withNewRole(temporary, "Mods")
            .withBit(temporary, textRoom, AccessBit.READ, true).withHolder(temporary, bob, true)

        val rebased = assertNotNull(saveOrStop(h, draft))
        spaces.roleOutcome = Outcome.Published
        spaces.calls.clear()
        val saved = save(h, rebased)

        assertTrue(saved)
        assertEquals(listOf("access", "assign"), spaces.calls)
        assertEquals(1, spaces.createdRoles.size)
        assertEquals(Triple(textRoom, real, setOf(AccessBit.READ)), spaces.accessSets.last())
        assertEquals(listOf(bob to real), spaces.assigned)
    }

    @Test
    fun saveSpace_stoppedPartWay_rebasedDraftStaysDirtyWithOnlyTheUnwrittenChanges() = runTest {
        val spaces = fakeSpaces(emptyList())
        spaces.roleOutcome = Outcome.Refused(SpaceEventRefusal.NotAdmin)
        val h = harness(spaces, emptyList())
        val mods = customRole("1")
        val draft = SpaceDraft.of(rolesDetails(mods)).withName("Chess").coloured(mods.roleId, "#E74C3C")

        val rebased = assertNotNull(saveOrStop(h, draft))

        val diff = rebased.diff()
        assertTrue(diff.space.isEmpty())
        assertEquals(listOf(RoleUpdate(mods.roleId, mapOf(SpaceMetadataKeys.COLOUR to "#E74C3C"))), diff.updated)
    }

    @Test
    fun saveSpace_whileRunning_busyIsTrueUntilTheCallsEnd() = runTest {
        val spaces = fakeSpaces(emptyList())
        val gate = CompletableDeferred<Unit>()
        spaces.metadataGate = gate
        val h = harness(spaces, emptyList())
        var saved = false

        h.controller.saveSpace(
            SpaceDraft.of(rolesDetails()).withName("Chess"),
            onSaved = { saved = true },
            onStopped = {})

        assertTrue(h.controller.busy.value)
        assertFalse(saved)
        gate.complete(Unit)
        awaitIdle(h.controller)
        assertTrue(saved)
        assertFalse(h.controller.busy.value)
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

    private fun member(id: AccountId, status: RoomMemberStatus) =
        SpaceMemberView(id, RoomMemberRole.MEMBER, status, emptySet())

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
    fun canInvite_archivedSpaceAdmin_isTrue() {
        assertTrue(item(localRole = RoomMemberRole.ADMIN, joinPolicy = JoinPolicy.CLOSED, archived = true).canInvite)
    }

    @Test
    fun canInvite_archivedSpaceMemberOfClosedSpace_isFalse() {
        assertFalse(item(localRole = RoomMemberRole.MEMBER, joinPolicy = JoinPolicy.CLOSED, archived = true).canInvite)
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
        spaces.inviteOutcome = Outcome.Refused(SpaceEventRefusal.TargetNotEligible)
        val h = harness(spaces, emptyList())

        h.controller.invite(item(), setOf(bob)) { }
        awaitToast(h)
        awaitIdle(h.controller)

        assertEquals(listOf(RefusalText.space(SpaceEventRefusal.TargetNotEligible) to ToastKind.Error), h.toasts.value)
    }

    private fun withMetadata(view: RoomView, vararg fields: Pair<String, String>) =
        RoomView(view.view.copy(metadata = fields.toMap()), view.item)

    private fun treeRooms() = listOf(
        withMetadata(linked(roomSpec(textRoom, "general")), "category" to "Chat", "order" to "2"),
        withMetadata(linked(roomSpec(voiceRoom, "lounge")), "category" to "Chat", "order" to "4"),
    )

    @Test
    fun placeRoom_swappedRooms_writeASingleOrderKey() = runTest {
        val rooms = treeRooms()
        val h = harness(fakeSpaces(rooms), rooms)
        awaitSpaces(h.controller)
        var settled = false

        h.controller.placeRoom(h.controller.spaces.value.single(), voiceRoom, RoomSlot("Chat", null)) { settled = true }
        awaitIdle(h.controller)

        assertEquals(setOf("order"), h.spaces.roomMetadataSets.single().second.keys)
        assertTrue(settled)
    }

    @Test
    fun placeRoom_droppedOutOfItsCategory_alsoRemovesTheCategory() = runTest {
        val rooms = treeRooms()
        val h = harness(fakeSpaces(rooms), rooms)
        awaitSpaces(h.controller)

        h.controller.placeRoom(h.controller.spaces.value.single(), textRoom, RoomSlot(null, null)) { }
        awaitIdle(h.controller)

        assertEquals(mapOf<String, String?>("category" to null), h.spaces.roomMetadataSets.single().second)
    }

    @Test
    fun placeRoom_sameSlot_writesNothingButSettles() = runTest {
        val rooms = treeRooms()
        val h = harness(fakeSpaces(rooms), rooms)
        awaitSpaces(h.controller)
        var settled = false

        h.controller.placeRoom(h.controller.spaces.value.single(), textRoom, RoomSlot("Chat", null)) { settled = true }
        awaitIdle(h.controller)

        assertTrue(h.spaces.roomMetadataSets.isEmpty())
        assertTrue(settled)
    }

    @Test
    fun placeRoom_refused_toastsTheRefusalAndStopsTheWrites() = runTest {
        val rooms = treeRooms()
        val spaces = fakeSpaces(rooms)
        spaces.roomOutcome = Outcome.Refused(SpaceEventRefusal.NotAdmin)
        val h = harness(spaces, rooms)
        awaitSpaces(h.controller)
        var settled = false

        h.controller.placeRoom(h.controller.spaces.value.single(), voiceRoom, RoomSlot("Chat", null)) { settled = true }
        awaitToast(h)
        awaitIdle(h.controller)

        assertEquals(1, spaces.roomMetadataSets.size)
        assertEquals(listOf(RefusalText.space(SpaceEventRefusal.NotAdmin) to ToastKind.Error), h.toasts.value)
        assertTrue(settled)
    }

    @Test
    fun moveRoomToCategory_newName_writesCategoryAndOrderInOneCallThenReportsDone() = runTest {
        val rooms = treeRooms()
        val h = harness(fakeSpaces(rooms), rooms)
        awaitSpaces(h.controller)
        var done = false

        h.controller.moveRoomToCategory(h.controller.spaces.value.single(), textRoom, "Games") { done = true }
        awaitIdle(h.controller)

        val (roomId, fields) = h.spaces.roomMetadataSets.single()
        assertEquals(textRoom, roomId)
        assertEquals("Games", fields["category"])
        assertTrue(fields.getValue("order")!! > "4")
        assertTrue(done)
    }

    @Test
    fun moveRoomToCategory_refused_doesNotReportDone() = runTest {
        val rooms = treeRooms()
        val spaces = fakeSpaces(rooms)
        spaces.roomOutcome = Outcome.Refused(SpaceEventRefusal.NotAdmin)
        val h = harness(spaces, rooms)
        awaitSpaces(h.controller)
        var done = false

        h.controller.moveRoomToCategory(h.controller.spaces.value.single(), textRoom, "Games") { done = true }
        awaitToast(h)
        awaitIdle(h.controller)

        assertFalse(done)
    }

    @Test
    fun renameCategory_writesTheNewNameOnEachRoomOfIt() = runTest {
        val rooms = treeRooms()
        val h = harness(fakeSpaces(rooms), rooms)
        awaitSpaces(h.controller)

        h.controller.renameCategory(h.controller.spaces.value.single(), "Chat", "Talk") { }
        awaitIdle(h.controller)

        assertEquals(
            mapOf(textRoom to mapOf<String, String?>("category" to "Talk"), voiceRoom to mapOf("category" to "Talk")),
            h.spaces.roomMetadataSets.toMap(),
        )
    }

    @Test
    fun setRoomArchived_publishesTheFlagForTheRoom() = runTest {
        val rooms = treeRooms()
        val h = harness(fakeSpaces(rooms), rooms)

        h.controller.setRoomArchived(spaceId, textRoom, archived = true)
        awaitIdle(h.controller)

        assertEquals(listOf(textRoom to true), h.spaces.roomArchives)
    }

    @Test
    fun setRoomArchived_refused_toastsTheRefusal() = runTest {
        val rooms = treeRooms()
        val spaces = fakeSpaces(rooms)
        spaces.roomOutcome = Outcome.Refused(SpaceEventRefusal.NotAdmin)
        val h = harness(spaces, rooms)

        h.controller.setRoomArchived(spaceId, textRoom, archived = false)
        awaitToast(h)

        assertEquals(listOf(RefusalText.space(SpaceEventRefusal.NotAdmin) to ToastKind.Error), h.toasts.value)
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
        assertEquals(
            RoomAccess(canWrite = false, canReact = false, canPin = false, archived = true),
            roomAccess(bits, archived = true),
        )
    }

    @Test
    fun manageMember_eachAction_callsItsServiceMethodForTheTarget() = runTest {
        val spaces = fakeSpaces(emptyList())
        val h = harness(spaces, emptyList())
        val expected = mapOf(
            MemberAction.KICK to "kick:bob",
            MemberAction.BAN to "ban:bob",
            MemberAction.UNBAN to "unban:bob",
            MemberAction.GRANT_ADMIN to "grantAdmin:bob",
            MemberAction.REVOKE_ADMIN to "revokeAdmin:bob",
            MemberAction.WITHDRAW_INVITE to "withdraw:bob",
        )

        for ((action, call) in expected) {
            h.controller.manageMember(spaceId, bob, action)
            awaitIdle(h.controller)
            assertEquals(call, spaces.memberCalls.last())
        }

        assertEquals(expected.size, spaces.memberCalls.size)
        assertTrue(h.toasts.value.isEmpty())
    }

    @Test
    fun manageMember_resendOffer_invitesAgainAndToastsSuccess() = runTest {
        val spaces = fakeSpaces(emptyList())
        val h = harness(spaces, emptyList())

        h.controller.manageMember(spaceId, bob, MemberAction.RESEND_OFFER)
        awaitToast(h)

        assertEquals(listOf(bob), spaces.invited)
        assertTrue(spaces.shared.isEmpty())
        assertEquals(ToastKind.Success, h.toasts.value.single().second)
    }

    @Test
    fun manageMember_refused_toastsTheRefusalText() = runTest {
        val spaces = fakeSpaces(emptyList())
        spaces.memberOutcome = Outcome.Refused(SpaceEventRefusal.OwnerIrrevocable)
        val h = harness(spaces, emptyList())

        h.controller.manageMember(spaceId, bob, MemberAction.KICK)
        awaitToast(h)

        assertEquals(
            RefusalText.space(SpaceEventRefusal.OwnerIrrevocable) to ToastKind.Error,
            h.toasts.value.single(),
        )
    }

    @Test
    fun manageMember_refusedResend_doesNotToastSuccess() = runTest {
        val spaces = fakeSpaces(emptyList())
        spaces.inviteOutcome = Outcome.Refused(SpaceEventRefusal.TargetNotEligible)
        val h = harness(spaces, emptyList())

        h.controller.manageMember(spaceId, bob, MemberAction.RESEND_OFFER)
        awaitToast(h)

        assertEquals(ToastKind.Error, h.toasts.value.single().second)
    }

    @Test
    fun setSpaceArchived_archivesOrUnarchives() = runTest {
        val spaces = fakeSpaces(emptyList())
        val h = harness(spaces, emptyList())

        h.controller.setSpaceArchived(spaceId, true)
        awaitIdle(h.controller)
        h.controller.setSpaceArchived(spaceId, false)
        awaitIdle(h.controller)

        assertEquals(listOf("archive", "unarchive"), spaces.memberCalls)
    }

    @Test
    fun setSpaceArchived_refused_toastsTheRefusalText() = runTest {
        val spaces = fakeSpaces(emptyList())
        spaces.memberOutcome = Outcome.Refused(SpaceEventRefusal.NotOwner)
        val h = harness(spaces, emptyList())

        h.controller.setSpaceArchived(spaceId, true)
        awaitToast(h)

        assertEquals(RefusalText.space(SpaceEventRefusal.NotOwner) to ToastKind.Error, h.toasts.value.single())
    }

    @Test
    fun leaveSpace_member_leavesWithoutSuccessorAndReportsIt() = runTest {
        val spaces = fakeSpaces(emptyList())
        val h = harness(spaces, emptyList())
        var left = false

        h.controller.leaveSpace(spaceId, null) { left = true }
        awaitIdle(h.controller)

        assertEquals(listOf<AccountId?>(null), spaces.leaves)
        assertTrue(left)
    }

    @Test
    fun leaveSpace_owner_passesTheSuccessor() = runTest {
        val spaces = fakeSpaces(emptyList())
        val h = harness(spaces, emptyList())

        h.controller.leaveSpace(spaceId, bob) {}
        awaitIdle(h.controller)

        assertEquals(listOf<AccountId?>(bob), spaces.leaves)
    }

    @Test
    fun leaveSpace_refusedWithoutASuccessor_toastsAndDoesNotReportLeft() = runTest {
        val spaces = fakeSpaces(emptyList())
        spaces.memberOutcome = Outcome.Refused(SpaceEventRefusal.InvalidSuccessor)
        val h = harness(spaces, emptyList())
        var left = false

        h.controller.leaveSpace(spaceId, null) { left = true }
        awaitToast(h)
        awaitIdle(h.controller)

        assertFalse(left)
        assertEquals(RefusalText.space(SpaceEventRefusal.InvalidSuccessor) to ToastKind.Error, h.toasts.value.single())
    }

    @Test
    fun saveSpace_joinPolicy_isWrittenAfterTheSpaceMetadataAndBeforeThePictures() = runTest {
        val spaces = fakeSpaces(emptyList())
        val h = harness(spaces, emptyList())
        val draft = SpaceDraft.of(rolesDetails()).withName("Chess").withJoinPolicy(JoinPolicy.CLOSED)
            .withMedia(SpaceMediaKeys.ICON, ProfileImageChange.Replace(picture()))

        save(h, draft)

        assertEquals(listOf("space", "policy", "media"), spaces.calls)
        assertEquals(listOf(JoinPolicy.CLOSED), spaces.policies)
    }

    @Test
    fun saveSpace_onlyJoinPolicy_writesNoMetadata() = runTest {
        val spaces = fakeSpaces(emptyList())
        val h = harness(spaces, emptyList())

        save(h, SpaceDraft.of(rolesDetails()).withJoinPolicy(JoinPolicy.CLOSED))

        assertEquals(listOf("policy"), spaces.calls)
    }

    @Test
    fun saveSpace_refusedJoinPolicy_stopsWithItStillToWrite() = runTest {
        val spaces = fakeSpaces(emptyList())
        spaces.policyOutcome = Outcome.Refused(SpaceEventRefusal.NotAdmin)
        val h = harness(spaces, emptyList())
        val draft = SpaceDraft.of(rolesDetails()).withName("Chess").withJoinPolicy(JoinPolicy.CLOSED)

        val stopped = saveOrStop(h, draft)

        assertEquals(JoinPolicy.CLOSED, stopped?.diff()?.joinPolicy)
        assertEquals(RefusalText.space(SpaceEventRefusal.NotAdmin) to ToastKind.Error, h.toasts.value.single())
    }
}
