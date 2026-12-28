package org.yapyap.orchestrator.runtime.settings

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.ServiceWorld
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.dag.DefaultDagEngine
import org.yapyap.orchestrator.dag.DefaultDirectRooms
import org.yapyap.orchestrator.file.MediaPush
import org.yapyap.orchestrator.fold.room.DefaultRoomEventProjector
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.room.DefaultRoomService
import org.yapyap.orchestrator.runtime.room.RoomEventRefusal
import org.yapyap.orchestrator.space.SpaceViewReader
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId
import org.yapyap.protocol.SpaceRailEntry
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.FakeSignatureProvider
import org.yapyap.testfixtures.RecordingOutgoingAttachments
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.uuid.Uuid

/**
 * The settings service and the room service over the real engine, projector and stores: what a device writes into its
 * self room (docs/greenfield/self-room.md §3, §4), and what it then shows.
 */
class SelfRoomServicesTest {
    private val phone = Device("phone")
    private val laptop = Device("laptop")

    @AfterTest
    fun close() {
        phone.world.close()
        laptop.world.close()
    }

    private val room = RoomId(Uuid.random())
    private val friend = AccountId("friend")

    /** One device of the account, with all it takes to write and fold the self room. */
    private class Device(name: String) {
        val world = ServiceWorld(localDevice = PeerId(name))
        private val stores = world.stores
        val directRooms = DefaultDirectRooms(stores.identity, world.identities, world.crypto)
        val engine = DefaultDagEngine(
            messageRepository = stores.messages,
            causalHoldRepository = stores.causalHolds,
            roomRepository = stores.rooms,
            directRooms = directRooms,
            identityReader = stores.identity,
            localIdentity = world.identities,
            signatureProvider = FakeSignatureProvider(),
            cryptoProvider = world.crypto,
            clock = FakeClock(epochSeconds(1_000)),
        )
        val projector = DefaultRoomEventProjector(
            pipeline = world.pipeline,
            dagEngine = engine,
            globalEventProjector = world.globalEvents,
            messageRepository = stores.messages,
            roomRepository = stores.rooms,
            foldStore = stores.roomFold,
            identityReader = stores.identity,
            localIdentity = world.identities,
            cryptoProvider = world.crypto,
            messageCarrier = world.carrier,
            mediaPush = MediaPush(RecordingOutgoingAttachments(), stores.rooms, world.identities),
            config = MutableStateFlow(OrchestratorConfig()),
            directRooms = directRooms,
        )
        val settings = DefaultAccountSettingsService(stores.accountSettings, projector)
        val rooms = DefaultRoomService(
            projector, stores.rooms, stores.messages, world.pipeline, engine, stores.identity, world.identities,
            SpaceViewReader(stores.rooms, stores.spaces, world.crypto), stores.metadata, directRooms, world.globalEvents,
        )
        val sent: List<DagPayload> get() = world.carrier.sent.map { it.payload }

        suspend fun boot(scope: TestScope, provisional: Boolean = false) {
            world.local(provisional = provisional)
            projector.start(scope.backgroundScope)
            settings.start(scope.backgroundScope)
            rooms.start(scope.backgroundScope)
            scope.runCurrent()
        }

        /** Takes in what [other] sent, folded as at a start. */
        suspend fun receive(other: Device, scope: TestScope) {
            projector.stop()
            other.sent.forEach { engine.ingest(it) }
            projector.start(scope.backgroundScope)
            scope.runCurrent()
        }
    }

    @Test
    fun settings_nothingWritten_areTheDefaultsOnceRead() = runTest {
        assertNull(phone.settings.settings.value)

        phone.boot(this)

        assertEquals(AccountSettings(), phone.settings.settings.value)
    }

    @Test
    fun setters_firstWrite_createTheRoomAndShowTheSettings() = runTest {
        phone.boot(this)
        val rail = listOf(SpaceRailEntry.Space(SpaceId(RoomId(Uuid.random()))))

        assertEquals(Outcome.Published, phone.settings.setRoomHidden(room, true))
        phone.settings.setRoomMuted(room, true)
        phone.settings.setRoomPinned(room, true)
        phone.settings.setSpaceRail(rail)
        phone.settings.setFriendRequestCooldown(7)
        phone.settings.markFriendRequestsSeen(mapOf(friend to epochSeconds(5)))
        runCurrent()

        assertEquals(
            AccountSettings(setOf(room), setOf(room), setOf(room), rail, 7, mapOf(friend to epochSeconds(5))),
            phone.settings.settings.value,
        )
        // The genesis, then a node per setting, all to the account's own devices.
        assertEquals(7, phone.sent.size)
        assertEquals(setOf(phone.world.localAccount), phone.world.carrier.sent.map { it.target }.toSet())
    }

    @Test
    fun setters_valueAlreadySet_sendNothing() = runTest {
        phone.boot(this)
        phone.settings.setRoomMuted(room, true)
        phone.settings.markFriendRequestsSeen(mapOf(friend to epochSeconds(5)))
        val before = phone.sent.size

        assertEquals(Outcome.Published, phone.settings.setRoomMuted(room, true))
        assertEquals(Outcome.Published, phone.settings.setRoomPinned(room, false))
        assertEquals(Outcome.Published, phone.settings.markFriendRequestsSeen(mapOf(friend to epochSeconds(5))))
        assertEquals(Outcome.Published, phone.settings.markFriendRequestsSeen(emptyMap()))

        assertEquals(before, phone.sent.size)
    }

    @Test
    fun setters_deviceNotConfirmed_areRefused() = runTest {
        phone.boot(this, provisional = true)

        assertEquals(
            Outcome.Refused(AccountSettingsRefusal.NOT_READY),
            phone.settings.setRoomHidden(room, true),
        )
    }

    @Test
    fun takeOver_twoDevices_addUpAndDoNotBringBackWhatWasChanged() = runTest {
        phone.boot(this)
        laptop.boot(this)
        val other = RoomId(Uuid.random())
        phone.settings.takeOver(AccountSettings(hiddenRooms = setOf(room), friendRequestCooldownDays = 3))
        phone.settings.setRoomHidden(room, false)

        laptop.receive(phone, this)
        laptop.settings.takeOver(
            AccountSettings(hiddenRooms = setOf(room, other), mutedRooms = setOf(room), friendRequestCooldownDays = 9),
        )
        runCurrent()

        val expected = AccountSettings(hiddenRooms = setOf(other), mutedRooms = setOf(room), friendRequestCooldownDays = 3)
        assertEquals(expected, laptop.settings.settings.value)
        phone.receive(laptop, this)
        assertEquals(expected, phone.settings.settings.value)
    }

    @Test
    fun takeOver_twice_sendsNothingMore() = runTest {
        phone.boot(this)
        val old = AccountSettings(mutedRooms = setOf(room), friendRequestCooldownDays = 3)
        phone.settings.takeOver(old)
        val before = phone.sent.size

        assertEquals(Outcome.Published, phone.settings.takeOver(old))

        assertEquals(before, phone.sent.size)
    }

    @Test
    fun takeOver_moreThanOneEventHolds_isSplit() = runTest {
        phone.boot(this)
        val muted = List(300) { RoomId(Uuid.random()) }.toSet()

        phone.settings.takeOver(AccountSettings(mutedRooms = muted))
        runCurrent()

        assertEquals(muted, phone.settings.settings.value?.mutedRooms)
        assertEquals(3, phone.sent.size)
    }

    @Test
    fun rooms_selfRoom_isListedOnceBeforeAndAfterItsFirstWrite() = runTest {
        phone.boot(this)
        val unwritten = phone.rooms.rooms.value.single()
        assertEquals(RoomType.SELF, unwritten.type)
        assertEquals(phone.directRooms.selfRoom(), unwritten.roomId)
        assertEquals(unwritten, phone.rooms.room(unwritten.roomId))

        phone.settings.setRoomMuted(room, true)
        runCurrent()

        val written = phone.rooms.rooms.value.single()
        assertEquals(unwritten.roomId, written.roomId)
        assertEquals(unwritten.members, written.members)
        assertEquals(AccessBit.GRANTABLE + AccessBit.READ, written.accessBits)
        assertEquals(false, written.ownStart)
    }

    @Test
    fun rooms_deviceNotConfirmed_doNotListTheSelfRoom() = runTest {
        phone.boot(this, provisional = true)

        assertEquals(emptyList(), phone.rooms.rooms.value)
    }

    @Test
    fun rooms_selfRoomOfAnotherAccount_isNotShown() = runTest {
        phone.boot(this)
        phone.world.account(friend)
        phone.world.device(friend, PeerId("friend-device"))
        val stranger = ServiceWorld(friend, PeerId("friend-device"))
        val foreign = DefaultDirectRooms(stranger.stores.identity, stranger.identities, stranger.crypto).selfRoom()
        phone.world.commitRoom(foreign, RoomType.SELF, emptyList())
        stranger.close()

        assertNull(phone.rooms.room(foreign))
        assertEquals(phone.directRooms.selfRoom(), phone.rooms.rooms.value.single().roomId)
    }

    @Test
    fun membershipMutators_selfRoom_areRefused() = runTest {
        phone.boot(this)
        val self = assertNotNull(phone.rooms.rooms.value.single()).roomId
        val refused = Outcome.Refused(RoomEventRefusal.SelfRoom)

        assertEquals(refused, phone.rooms.addMember(self, friend))
        assertEquals(refused, phone.rooms.removeMember(self, friend))
        assertEquals(refused, phone.rooms.leaveRoom(self))
        phone.settings.setRoomMuted(room, true)
        assertEquals(refused, phone.rooms.leaveRoom(self))
    }
}
