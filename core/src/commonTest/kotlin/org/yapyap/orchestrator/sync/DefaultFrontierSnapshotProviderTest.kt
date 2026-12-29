package org.yapyap.orchestrator.sync

import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.orchestrator.dag.DefaultDerivedRooms
import org.yapyap.orchestrator.identity.IdentityReader
import org.yapyap.persistence.ChatWorld
import org.yapyap.persistence.seedLocalAccountAndDevice
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.routing.router.DeviceRole
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.testfixtures.FakeLocalConfirmation
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.uuid.Uuid

class DefaultFrontierSnapshotProviderTest {

    private val local = AccountId("local-account")
    private val peerAccount = AccountId("peer-account")
    private val localDevice = PeerId("local-device")
    private val crypto = DefaultCryptoProvider()

    private val world = ChatWorld()
    private val reader = object : IdentityReader by FakeLocalConfirmation() {
        override suspend fun getAllAccountIds(): Set<AccountId> = setOf(local, peerAccount)
    }
    private val identities = FakeIdentities(localDeviceId = localDevice, localAccountId = local)
    private val rooms = world.rooms
    private val provider = DefaultFrontierSnapshotProvider(
        rooms,
        world.messages,
        DefaultRoomVisibility(world.messages, rooms),
        localDevice,
    )

    @AfterTest
    fun closeDb() = world.close()

    /** The provider finds the local device's rooms through the account that owns it. */
    private fun frontierTest(body: suspend () -> Unit) = runTest {
        seedLocalAccountAndDevice(world.database, local, localDevice)
        body()
    }

    private suspend fun store(room: RoomId, sender: AccountId, parents: List<MessageId> = emptyList()): MessageId =
        world.store(world.text(sender, parents, room)).messageId

    private suspend fun directRoom(status: RoomMemberStatus, boundary: MessageId? = null): RoomId {
        val room = checkNotNull(DefaultDerivedRooms(reader, identities, crypto).directWith(peerAccount)).roomId
        world.addRoom(RoomType.DIRECT, room)
        world.join(local, room)
        world.join(peerAccount, room, status = status, removalNode = boundary)
        return room
    }

    @Test
    fun latestRoomFrontiers_sharedRoom_advertisesItsFrontier() = frontierTest {
        val room = RoomId(Uuid.random())
        world.addRoom(id = room)
        world.join(local, room)
        world.join(peerAccount, room)
        val root = store(room, local)
        val tip = store(room, peerAccount, listOf(root))

        assertEquals(listOf(room to listOf(tip)), provider.latestRoomFrontiers(peerAccount, DeviceRole.USER))
    }

    @Test
    fun latestRoomFrontiers_relayDevice_advertisesTheGlobalChainOnly() = frontierTest {
        val room = world.addRoom()
        for (shared in listOf(room, RoomId.GLOBAL)) {
            world.join(local, shared)
            world.join(peerAccount, shared)
        }
        store(room, local)
        val globalTip = store(RoomId.GLOBAL, local)

        assertEquals(listOf(RoomId.GLOBAL to listOf(globalTip)), provider.latestRoomFrontiers(peerAccount, DeviceRole.RELAY))
        assertEquals(2, provider.latestRoomFrontiers(peerAccount, DeviceRole.USER).size)
    }

    @Test
    fun latestRoomFrontiers_removedFromATextRoom_doesNotAdvertiseIt() = frontierTest {
        val room = RoomId(Uuid.random())
        world.addRoom(id = room)
        world.join(local, room)
        val root = store(room, local)
        world.join(peerAccount, room, status = RoomMemberStatus.REMOVED, mask = 0, removalNode = root)

        assertEquals(emptyList(), provider.latestRoomFrontiers(peerAccount, DeviceRole.USER))
    }

    @Test
    fun latestRoomFrontiers_friendlyDirectRoom_advertisesItsFullFrontierOnce() = frontierTest {
        val room = directRoom(RoomMemberStatus.ACTIVE)
        val root = store(room, local)
        val tip = store(room, peerAccount, listOf(root))

        assertEquals(listOf(room to listOf(tip)), provider.latestRoomFrontiers(peerAccount, DeviceRole.USER))
    }

    @Test
    fun latestRoomFrontiers_directRoomOfABlockedAccount_advertisesTheFrontierWithoutTheBlock() = frontierTest {
        val room = directRoom(RoomMemberStatus.ACTIVE)
        val visible = store(room, peerAccount)
        val block = store(room, local, listOf(visible))
        store(room, local, listOf(block))
        world.join(peerAccount, room, status = RoomMemberStatus.REMOVED, mask = 0, removalNode = block)

        assertEquals(listOf(room to listOf(visible)), provider.latestRoomFrontiers(peerAccount, DeviceRole.USER))
    }

    @Test
    fun latestRoomFrontiers_blockedAccountAndASharedRoom_advertisesBoth() = frontierTest {
        val shared = RoomId(Uuid.random())
        world.addRoom(id = shared)
        world.join(local, shared)
        world.join(peerAccount, shared)
        val sharedTip = store(shared, local)
        val room = directRoom(RoomMemberStatus.ACTIVE)
        val visible = store(room, peerAccount)
        val block = store(room, local, listOf(visible))
        world.join(peerAccount, room, status = RoomMemberStatus.REMOVED, mask = 0, removalNode = block)

        assertEquals(
            setOf(shared to listOf(sharedTip), room to listOf(visible)),
            provider.latestRoomFrontiers(peerAccount, DeviceRole.USER).toSet(),
        )
    }

    @Test
    fun latestRoomFrontiers_noDirectRoomStored_advertisesNothing() = frontierTest {
        assertEquals(emptyList(), provider.latestRoomFrontiers(peerAccount, DeviceRole.USER))
    }
}
