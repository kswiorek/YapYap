package org.yapyap.gui.state

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.jetbrains.compose.resources.getString
import org.yapyap.gui.state.RoomFixtures.account
import org.yapyap.gui.state.RoomFixtures.me
import org.yapyap.gui.state.RoomFixtures.room
import org.yapyap.gui.state.RoomFixtures.text
import org.yapyap.orchestrator.runtime.CreateResult
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.friend.FriendService
import org.yapyap.orchestrator.runtime.friend.Relations
import org.yapyap.orchestrator.runtime.message.MessagingService
import org.yapyap.orchestrator.runtime.message.RoomPreview
import org.yapyap.orchestrator.runtime.room.CreateRoomRefusal
import org.yapyap.orchestrator.runtime.room.RoomDetails
import org.yapyap.orchestrator.runtime.room.RoomEventRefusal
import org.yapyap.orchestrator.runtime.room.RoomService
import org.yapyap.orchestrator.runtime.settings.AccountSettings
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.room_self_title

private const val UNUSED = "not used by RoomsController"

class RoomsControllerTest {
    private val alice = AccountId("alice")

    private val roomA = room(name = "Alpha")
    private val roomB = room(name = "Beta")
    private val roomC = room(name = "Gamma")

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

    private fun preview(atMillis: Long, text: String) =
        RoomFixtures.preview(text(text, from = alice, at = Instant.fromEpochMilliseconds(atMillis)))

    private fun TestScope.items(
        rooms: List<RoomDetails>,
        messaging: MessagingService,
        friends: FriendService = FakeFriendService(),
        settings: AccountSettings? = AccountSettings(),
    ): RoomsController {
        val identity = FakeIdentityService(listOf(account(me, "Me", local = true), account(alice, "Alice")))
        val runtime = FakeOrchestratorRuntime(
            messaging = messaging, identity = identity, rooms = FixedRooms(rooms), friends = friends,
            accountSettings = FakeAccountSettingsService(settings),
        )
        return RoomsController(backgroundScope, runtime).also { it.start() }
    }

    /** Titles are read from resources off the test dispatcher. */
    private suspend fun awaitItems(
        controller: RoomsController,
        accept: (List<RoomListItem>) -> Boolean = { it.isNotEmpty() },
    ) {
        awaitSignal { controller.items.first(accept) }
    }

    @Test
    fun items_unreadMentions_areCountedWhateverComesAfterAndGoneOnceRead() = runTest {
        val messaging = FakeMessagingService()
        val myId = AccountId("ab".repeat(32))
        fun arrive(text: String) = messaging.arrive(roomA.roomId, text(text))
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
                roomA.roomId to preview(100, "old"),
                roomB.roomId to preview(300, "new"),
                roomC.roomId to null,
            ),
        )
        val controller = items(
            listOf(roomA, roomB, roomC), messaging, settings = AccountSettings(pinnedRooms = setOf(roomC.roomId)),
        )
        awaitItems(controller)
        assertEquals(listOf("Gamma", "Beta", "Alpha"), controller.items.value.map { it.title })
    }

    @Test
    fun items_unread_followsTheCoresReadState() = runTest {
        val messaging = FakeMessagingService()
        messaging.arrive(roomA.roomId, text())
        val controller = items(listOf(roomA, roomB), messaging)
        awaitItems(controller)
        assertEquals(listOf("Alpha"), controller.items.value.filter { it.unread }.map { it.title })

        messaging.markRead(roomA.roomId)
        awaitItems(controller) { rows -> rows.none { it.unread } }
    }

    @Test
    fun items_previewReadFails_roomStaysListedWithoutPreview() = runTest {
        val messaging = PreviewMessaging(mapOf(roomB.roomId to preview(5, "x")), failing = setOf(roomA.roomId))
        val controller = items(listOf(roomA, roomB), messaging)
        awaitItems(controller)
        val byTitle = controller.items.value.associateBy { it.title }
        assertNull(byTitle.getValue("Alpha").preview)
        assertEquals(2, byTitle.size)
    }

    @Test
    fun items_unnamedRoomWithoutMembers_getsFallbackTitle() = runTest {
        val unnamed = room(name = "")
        val controller = items(listOf(unnamed), PreviewMessaging(emptyMap()))
        awaitItems(controller)
        assertTrue(controller.items.value.single().title.isNotBlank())
    }

    @Test
    fun items_unsupportedRoom_isListedButNotOpenableAndHasNoPreview() = runTest {
        val unsupported = room(name = "Future", type = RoomType.UNSUPPORTED)
        val messaging = PreviewMessaging(
            mapOf(unsupported.roomId to preview(500, "hidden"), roomA.roomId to preview(100, "hi")),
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
        val inSpace = room(name = "Lobby", spaceId = space)
        val controller = items(listOf(roomA, inSpace), PreviewMessaging(emptyMap()))
        awaitItems(controller)

        assertEquals(
            mapOf("Alpha" to null, "Lobby" to space),
            controller.items.value.associate { it.title to it.details.spaceId },
        )
    }

    @Test
    fun items_archivedRoom_readsOnlyWhateverItsBits() = runTest {
        val old = room(name = "Old", spaceId = SpaceId(RoomId(Uuid.random())), archived = true)
        val controller = items(listOf(old), PreviewMessaging(emptyMap()))
        awaitItems(controller)

        assertEquals(
            RoomAccess(canWrite = false, canReact = false, canPin = false, archived = true),
            controller.items.value.single().access,
        )
    }

    @Test
    fun items_selfRoom_hasATitleOfItsOwnAndSortsByItsLastMessage() = runTest {
        val self = room(name = "", type = RoomType.SELF, members = listOf(RoomFixtures.member(me)))
        val controller = items(listOf(self, roomA), PreviewMessaging(mapOf(roomA.roomId to preview(5, "x"))))
        awaitItems(controller)

        val rows = controller.items.value
        assertEquals(listOf(roomA.roomId, self.roomId), rows.map { it.details.roomId })
        assertEquals(RoomPlacement.MAIN, rows.last().placement)
        assertEquals(getString(Res.string.room_self_title), rows.last().title)
    }

    @Test
    fun items_hiddenRoom_isMarkedHidden() = runTest {
        val controller = items(
            listOf(roomA, roomB), PreviewMessaging(emptyMap()), settings = AccountSettings(hiddenRooms = setOf(roomB.roomId)),
        )
        awaitItems(controller)

        assertEquals(
            mapOf("Alpha" to false, "Beta" to true),
            controller.items.value.associate { it.title to it.hidden },
        )
    }

    @Test
    fun items_placementFollowsTheRelationsAsTheyChange() = runTest {
        val request = RoomFixtures.dm(alice, others = true)
        val friends = FakeFriendService()
        val controller = items(listOf(request), PreviewMessaging(emptyMap()), friends)
        awaitItems(controller)
        assertEquals(RoomPlacement.OTHERS, controller.items.value.single().placement)
        friends.relations.value = Relations.EMPTY.copy(friends = setOf(alice))
        awaitItems(controller) { it.single().placement == RoomPlacement.MAIN }
        friends.relations.value = Relations.EMPTY.copy(blocked = setOf(alice))
        awaitItems(controller) { it.single().placement == RoomPlacement.BLOCKED }
    }
}
