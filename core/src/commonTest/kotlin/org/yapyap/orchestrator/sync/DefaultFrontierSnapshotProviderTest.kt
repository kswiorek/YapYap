package org.yapyap.orchestrator.sync

import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.orchestrator.dag.DefaultDirectRooms
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.identity.AccountIdentity
import org.yapyap.routing.router.DeviceRole
import org.yapyap.testfixtures.FakeIdentityResolver
import org.yapyap.testfixtures.FakeMessageRepository
import org.yapyap.testfixtures.FakeRoomRepository
import org.yapyap.testfixtures.InMemoryIdentityStore
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.uuid.Uuid

class DefaultFrontierSnapshotProviderTest {

    private val local = AccountId("local-account")
    private val peerAccount = AccountId("peer-account")
    private val localDevice = PeerId("local-device")
    private val crypto = DefaultCryptoProvider()

    private val identities = InMemoryIdentityStore().also {
        it.accounts[local.id] = AccountIdentity(local, "local")
        it.accounts[peerAccount.id] = AccountIdentity(peerAccount, "peer")
    }
    private val resolver = FakeIdentityResolver(local, localDevice)
    private val rooms = FakeRoomRepository()
    private val messages = FakeMessageRepository()
    private val provider = DefaultFrontierSnapshotProvider(
        rooms,
        messages,
        DefaultRoomVisibility(messages, rooms),
        localDevice,
    )

    private var tick = 0L

    private suspend fun store(room: RoomId, sender: AccountId, parents: List<MessageId> = emptyList()): MessageId {
        val node = DagPayload.Text(
            messageId = MessageId(Uuid.random()),
            roomId = room,
            senderAccountId = sender,
            authorDeviceId = localDevice,
            prevIds = parents,
            createdAt = epochSeconds(++tick),
            text = "m",
        )
        messages.insert(node, isOrphaned = false, ancestryComplete = true, verificationState = VerificationState.VERIFIED)
        return node.messageId
    }

    private suspend fun directRoom(status: RoomMemberStatus, boundary: MessageId? = null): RoomId {
        val room = checkNotNull(DefaultDirectRooms(identities, resolver, crypto).roomWith(peerAccount))
        rooms.ensureRoomExists(room, RoomType.DIRECT, "")
        rooms.upsertMember(room, local, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE)
        rooms.upsertMember(room, peerAccount, RoomMemberRole.MEMBER, status, boundary)
        return room
    }

    @Test
    fun latestRoomFrontiers_sharedRoom_advertisesItsFrontier() = runTest {
        val room = RoomId(Uuid.random())
        rooms.ensureRoomExists(room, RoomType.TEXT_CHANNEL, "general")
        rooms.upsertMember(room, local, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE)
        rooms.upsertMember(room, peerAccount, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE)
        val root = store(room, local)
        val tip = store(room, peerAccount, listOf(root))

        assertEquals(listOf(room to listOf(tip)), provider.latestRoomFrontiers(peerAccount, DeviceRole.USER))
    }

    @Test
    fun latestRoomFrontiers_relayDevice_advertisesTheGlobalChainOnly() = runTest {
        val room = RoomId(Uuid.random())
        for (shared in listOf(room, RoomId.GLOBAL)) {
            rooms.ensureRoomExists(shared, RoomType.TEXT_CHANNEL, "")
            rooms.upsertMember(shared, local, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE)
            rooms.upsertMember(shared, peerAccount, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE)
        }
        store(room, local)
        val globalTip = store(RoomId.GLOBAL, local)

        assertEquals(listOf(RoomId.GLOBAL to listOf(globalTip)), provider.latestRoomFrontiers(peerAccount, DeviceRole.RELAY))
        assertEquals(2, provider.latestRoomFrontiers(peerAccount, DeviceRole.USER).size)
    }

    @Test
    fun latestRoomFrontiers_removedFromATextRoom_doesNotAdvertiseIt() = runTest {
        val room = RoomId(Uuid.random())
        rooms.ensureRoomExists(room, RoomType.TEXT_CHANNEL, "general")
        rooms.upsertMember(room, local, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE)
        val root = store(room, local)
        rooms.upsertMember(room, peerAccount, RoomMemberRole.MEMBER, RoomMemberStatus.REMOVED, root)

        assertEquals(emptyList(), provider.latestRoomFrontiers(peerAccount, DeviceRole.USER))
    }

    @Test
    fun latestRoomFrontiers_friendlyDirectRoom_advertisesItsFullFrontierOnce() = runTest {
        val room = directRoom(RoomMemberStatus.ACTIVE)
        val root = store(room, local)
        val tip = store(room, peerAccount, listOf(root))

        assertEquals(listOf(room to listOf(tip)), provider.latestRoomFrontiers(peerAccount, DeviceRole.USER))
    }

    @Test
    fun latestRoomFrontiers_directRoomOfABlockedAccount_advertisesTheFrontierWithoutTheBlock() = runTest {
        val room = directRoom(RoomMemberStatus.ACTIVE)
        val visible = store(room, peerAccount)
        val block = store(room, local, listOf(visible))
        store(room, local, listOf(block))
        rooms.upsertMember(room, peerAccount, RoomMemberRole.MEMBER, RoomMemberStatus.REMOVED, block)

        assertEquals(listOf(room to listOf(visible)), provider.latestRoomFrontiers(peerAccount, DeviceRole.USER))
    }

    @Test
    fun latestRoomFrontiers_blockedAccountAndASharedRoom_advertisesBoth() = runTest {
        val shared = RoomId(Uuid.random())
        rooms.ensureRoomExists(shared, RoomType.TEXT_CHANNEL, "general")
        rooms.upsertMember(shared, local, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE)
        rooms.upsertMember(shared, peerAccount, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE)
        val sharedTip = store(shared, local)
        val room = directRoom(RoomMemberStatus.ACTIVE)
        val visible = store(room, peerAccount)
        val block = store(room, local, listOf(visible))
        rooms.upsertMember(room, peerAccount, RoomMemberRole.MEMBER, RoomMemberStatus.REMOVED, block)

        assertEquals(
            setOf(shared to listOf(sharedTip), room to listOf(visible)),
            provider.latestRoomFrontiers(peerAccount, DeviceRole.USER).toSet(),
        )
    }

    @Test
    fun latestRoomFrontiers_noDirectRoomStored_advertisesNothing() = runTest {
        assertEquals(emptyList(), provider.latestRoomFrontiers(peerAccount, DeviceRole.USER))
    }
}
