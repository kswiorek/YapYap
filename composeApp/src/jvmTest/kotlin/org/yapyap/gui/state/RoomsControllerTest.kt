package org.yapyap.gui.state

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.yapyap.config.AvailableUpdate
import org.yapyap.gui.prefs.UiPreferencesController
import org.yapyap.media.Media
import org.yapyap.orchestrator.runtime.CreateResult
import org.yapyap.orchestrator.runtime.OrchestratorRuntime
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.account.AccountService
import org.yapyap.orchestrator.runtime.admin.AdminService
import org.yapyap.orchestrator.runtime.call.CallService
import org.yapyap.orchestrator.runtime.config.ConfigService
import org.yapyap.orchestrator.runtime.file.FileTransferService
import org.yapyap.orchestrator.runtime.friend.FriendService
import org.yapyap.orchestrator.runtime.friend.Relations
import org.yapyap.orchestrator.runtime.hosting.HostingService
import org.yapyap.orchestrator.runtime.identity.AccountAvailability
import org.yapyap.orchestrator.runtime.identity.AccountProfile
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.orchestrator.runtime.identity.AvailabilityLabel
import org.yapyap.orchestrator.runtime.identity.IdentityService
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.orchestrator.runtime.message.MessagingService
import org.yapyap.orchestrator.runtime.message.RoomPreview
import org.yapyap.orchestrator.runtime.onboarding.OnboardingService
import org.yapyap.orchestrator.runtime.push.PushService
import org.yapyap.orchestrator.runtime.room.CreateRoomRefusal
import org.yapyap.orchestrator.runtime.room.RoomDetails
import org.yapyap.orchestrator.runtime.room.RoomEventRefusal
import org.yapyap.orchestrator.runtime.room.RoomService
import org.yapyap.orchestrator.runtime.space.SpaceService
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.AccountRole
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId
import org.yapyap.routing.router.NodeActivity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid

private const val UNUSED = "not used by RoomsController"

class RoomsControllerTest {
    private val me = AccountId("me")
    private val alice = AccountId("alice")

    private val roomA = details("Alpha")
    private val roomB = details("Beta")
    private val roomC = details("Gamma")

    private fun details(
        name: String,
        type: RoomType = RoomType.TEXT_CHANNEL,
        spaceId: SpaceId? = null,
        archived: Boolean = false,
    ) = RoomDetails(
        RoomId(Uuid.random()), name, type, spaceId, archived, emptyList(),
        accessBits = setOf(AccessBit.READ, AccessBit.WRITE), hasNewerContent = false,
        directAccount = null, ownContent = false, othersContent = false, ownStart = false,
    )

    private fun account(id: AccountId, name: String, local: Boolean) = AccountView(
        accountId = id,
        displayName = name,
        role = AccountRole.MEMBER,
        status = IdentityStatus.ACTIVE,
        isLocal = local,
        availability = AccountAvailability(AvailabilityLabel.entries.first(), null),
        devices = emptyList(),
    )

    private fun preview(sender: AccountId, atMillis: Long, text: String) = RoomPreview(
        messageId = MessageId(Uuid.random()),
        senderAccountId = sender,
        timestamp = Instant.fromEpochMilliseconds(atMillis),
        item = MessageDisplayItem.Text(
            MessageId(Uuid.random()), sender, Instant.fromEpochMilliseconds(atMillis), text, emptyList(),
        ),
    )

    private inner class FixedIdentity : IdentityService {
        override val accounts = MutableStateFlow(listOf(account(me, "Me", true), account(alice, "Alice", false)))
        override val localAccount = MutableStateFlow<AccountView?>(account(me, "Me", true))
        override suspend fun account(accountId: AccountId): AccountView? = null
        override suspend fun profile(accountId: AccountId): AccountProfile? = null
        override val profileChanges: Flow<AccountId> = emptyFlow()
    }

    private class FixedRooms(rooms: List<RoomDetails>) : RoomService {
        override val rooms = MutableStateFlow(rooms)
        override suspend fun room(roomId: RoomId): RoomDetails? = rooms.value.firstOrNull { it.roomId == roomId }
        override suspend fun directRoom(account: AccountId): RoomId? = error(UNUSED)
        override suspend fun createRoom(
            name: String?,
            members: Set<AccountId>
        ): CreateResult<RoomId, CreateRoomRefusal> = error(UNUSED)

        override suspend fun addMember(roomId: RoomId, target: AccountId): Outcome<RoomEventRefusal> = error(UNUSED)
        override suspend fun removeMember(roomId: RoomId, target: AccountId): Outcome<RoomEventRefusal> = error(UNUSED)
        override suspend fun grantAdmin(roomId: RoomId, target: AccountId): Outcome<RoomEventRefusal> = error(UNUSED)
        override suspend fun revokeAdmin(roomId: RoomId, target: AccountId): Outcome<RoomEventRefusal> = error(UNUSED)
        override suspend fun leaveRoom(roomId: RoomId, successorAccountId: AccountId?): Outcome<RoomEventRefusal> =
            error(UNUSED)
    }

    private class PreviewMessaging(
        private val previews: Map<RoomId, RoomPreview?>,
        private val failing: Set<RoomId> = emptySet(),
    ) : MessagingService by FakeMessagingService() {
        override suspend fun roomPreview(roomId: RoomId, scanLimit: Int): RoomPreview? {
            check(roomId !in failing) { "read failed" }
            return previews[roomId]
        }
    }

    private fun TestScope.items(
        rooms: List<RoomDetails>,
        messaging: MessagingService,
        friends: FriendService = FakeFriendService(),
        configure: (UiPreferencesController) -> Unit = {},
    ): RoomsController {
        val prefs = UiPreferencesController(backgroundScope, { null }, { }, { })
        configure(prefs)
        val runtime = object : OrchestratorRuntime {
            override val messaging = messaging
            override val identity = FixedIdentity()
            override val rooms = FixedRooms(rooms)
            override val config: ConfigService get() = error(UNUSED)
            override val onboarding: OnboardingService get() = error(UNUSED)
            override val files: FileTransferService get() = error(UNUSED)
            override val admin: AdminService get() = error(UNUSED)
            override val account: AccountService get() = error(UNUSED)
            override val calls: CallService get() = error(UNUSED)
            override val spaces: SpaceService get() = error(UNUSED)
            override val friends = friends
            override val media: Media get() = error(UNUSED)
            override val push: PushService get() = error(UNUSED)
            override val hosting: HostingService get() = error(UNUSED)
            override val updates: StateFlow<AvailableUpdate?> get() = error(UNUSED)
            override val activity: StateFlow<NodeActivity> get() = error(UNUSED)
        }
        return RoomsController(backgroundScope, runtime, prefs).also { it.start() }
    }

    private suspend fun awaitItems(controller: RoomsController) = awaitItems(controller) { it.isNotEmpty() }

    /** Titles are read from resources off the test dispatcher, so this waits in real time. */
    private suspend fun awaitItems(controller: RoomsController, accept: (List<RoomListItem>) -> Boolean) {
        withContext(Dispatchers.Default) { withTimeout(10.seconds) { controller.items.first(accept) } }
    }

    @Test
    fun items_unreadMentions_areCountedWhateverComesAfterAndGoneOnceRead() = runTest {
        val messaging = FakeMessagingService()
        val myId = AccountId("ab".repeat(32))
        fun arrive(text: String) = messaging.arrive(roomA.roomId, preview(alice, 100, text).item)
        arrive("hi @${myId.id}")
        arrive("@everyone")
        arrive("nothing for you")

        assertEquals(2, unreadMentions(messaging, roomA.roomId, myId))

        val controller = items(listOf(roomA), messaging)
        suspend fun awaitMentions(count: Int) = awaitItems(controller) { it.singleOrNull()?.mentions == count }
        // The list's own account is not the one mentioned by id, so only the @everyone counts for it.
        awaitMentions(1)
        arrive("@everyone again")
        awaitMentions(2)
        messaging.markRead(roomA.roomId)
        awaitMentions(0)
    }

    @Test
    fun items_sortedByPinThenNewestPreviewThenName() = runTest {
        val messaging = PreviewMessaging(
            mapOf(
                roomA.roomId to preview(alice, 100, "old"),
                roomB.roomId to preview(alice, 300, "new"),
                roomC.roomId to null,
            ),
        )
        val controller = items(listOf(roomA, roomB, roomC), messaging) { prefs ->
            prefs.update { it.copy(pinnedRooms = listOf(roomKey(roomC.roomId))) }
        }
        awaitItems(controller)
        assertEquals(listOf("Gamma", "Beta", "Alpha"), controller.items.value.map { it.title })
    }

    @Test
    fun items_unread_followsTheCoresReadState() = runTest {
        val messaging = FakeMessagingService()
        val message = MessageId(Uuid.random())
        messaging.arrive(
            roomA.roomId,
            MessageDisplayItem.Text(message, alice, Instant.fromEpochMilliseconds(200), "hi", emptyList()),
        )
        val controller = items(listOf(roomA, roomB), messaging)
        awaitItems(controller)
        assertEquals(listOf("Alpha"), controller.items.value.filter { it.unread }.map { it.title })

        messaging.markRead(roomA.roomId)
        withContext(Dispatchers.Default) {
            withTimeout(10.seconds) { controller.items.first { rows -> rows.none { it.unread } } }
        }
    }

    @Test
    fun items_previewReadFails_roomStaysListedWithoutPreview() = runTest {
        val messaging = PreviewMessaging(mapOf(roomB.roomId to preview(alice, 5, "x")), failing = setOf(roomA.roomId))
        val controller = items(listOf(roomA, roomB), messaging)
        awaitItems(controller)
        val byTitle = controller.items.value.associateBy { it.title }
        assertNull(byTitle.getValue("Alpha").preview)
        assertEquals(2, byTitle.size)
    }

    @Test
    fun items_unnamedRoomWithoutMembers_getsFallbackTitle() = runTest {
        val unnamed = details("")
        val controller = items(listOf(unnamed), PreviewMessaging(emptyMap()))
        awaitItems(controller)
        assertTrue(controller.items.value.single().title.isNotBlank())
    }

    @Test
    fun items_unsupportedRoom_isListedButNotOpenableAndHasNoPreview() = runTest {
        val unsupported = details("Future", RoomType.UNSUPPORTED)
        val messaging = PreviewMessaging(
            mapOf(unsupported.roomId to preview(alice, 500, "hidden"), roomA.roomId to preview(alice, 100, "hi")),
        )
        val controller = items(listOf(roomA, unsupported), messaging)
        awaitItems(controller)
        val byTitle = controller.items.value.associateBy { it.title }
        assertEquals(2, byTitle.size)
        assertFalse(byTitle.getValue("Future").openable)
        assertNull(byTitle.getValue("Future").preview)
        assertFalse(byTitle.getValue("Future").unread)
        assertTrue(byTitle.getValue("Alpha").openable)
    }

    @Test
    fun items_roomOfASpace_isListedWithTheStandaloneRoomsAndKeepsItsSpace() = runTest {
        val space = SpaceId(RoomId(Uuid.random()))
        val inSpace = details("Lobby", spaceId = space)
        val controller = items(listOf(roomA, inSpace), PreviewMessaging(emptyMap()))
        awaitItems(controller)

        assertEquals(
            mapOf("Alpha" to null, "Lobby" to space),
            controller.items.value.associate { it.title to it.details.spaceId },
        )
    }

    @Test
    fun items_archivedRoom_readsOnlyWhateverItsBits() = runTest {
        val old = details("Old", spaceId = SpaceId(RoomId(Uuid.random())), archived = true)
        val controller = items(listOf(old), PreviewMessaging(emptyMap()))
        awaitItems(controller)

        assertEquals(
            RoomAccess(canWrite = false, canReact = false, canPin = false, archived = true),
            controller.items.value.single().access,
        )
    }

    @Test
    fun items_roomInTheHiddenPrefs_isMarkedHidden() = runTest {
        val controller = items(listOf(roomA, roomB), PreviewMessaging(emptyMap())) { prefs ->
            prefs.update { it.copy(hiddenRooms = listOf(roomKey(roomB.roomId))) }
        }
        awaitItems(controller)

        assertEquals(
            mapOf("Alpha" to false, "Beta" to true),
            controller.items.value.associate { it.title to it.hidden },
        )
    }

    @Test
    fun items_placementFollowsTheRelationsAsTheyChange() = runTest {
        val request = RoomFixtures.dm(alice, others = true).copy(roomId = RoomId(Uuid.random())).copy(name = "")
        val friends = FakeFriendService()
        val controller = items(listOf(request), PreviewMessaging(emptyMap()), friends)
        awaitItems(controller)
        assertEquals(RoomPlacement.OTHERS, controller.items.value.single().placement)
        friends.relations.value = Relations.EMPTY.copy(friends = setOf(alice))
        withContext(Dispatchers.Default) {
            withTimeout(10.seconds) { controller.items.first { it.single().placement == RoomPlacement.MAIN } }
        }
        friends.relations.value = Relations.EMPTY.copy(blocked = setOf(alice))
        withContext(Dispatchers.Default) {
            withTimeout(10.seconds) { controller.items.first { it.single().placement == RoomPlacement.BLOCKED } }
        }
    }
}
