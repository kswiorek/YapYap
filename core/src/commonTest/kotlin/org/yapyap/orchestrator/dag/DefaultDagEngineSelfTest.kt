package org.yapyap.orchestrator.dag

import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.identity.IdentityReader
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.envelopes.AccountSetting
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.RoomEventPayload
import org.yapyap.testfixtures.FakeLocalConfirmation
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.uuid.Uuid

/** The engine's rules for self rooms (docs/modules/self-room.md §2): who may write in one, its genesis, the mint. */
class DefaultDagEngineSelfTest {
    private val local = AccountId("local")
    private val peer = AccountId("peer")
    private val localDevice = PeerId("local-device")
    private val otherDevice = PeerId("other-device")
    private val peerDevice = PeerId("peer-device")

    private var provisional = false
    private var known = setOf(local, peer)
    private val reader: IdentityReader = object : IdentityReader by FakeLocalConfirmation() {
        override suspend fun getAllAccountIds(): Set<AccountId> = known
        override suspend fun isDeviceProvisional(deviceId: PeerId): Boolean = provisional
    }
    private val dag = DagHarness(local, localDevice, identityReader = reader, derivedRooms = true)
    private val engine = dag.engine

    @AfterTest
    fun closeDb() = dag.close()

    private suspend fun selfRoom(): RoomId = RoomIds.selfRoomId(dag.crypto, local)

    private fun genesis(
        roomId: RoomId,
        author: AccountId = local,
        device: PeerId = otherDevice,
        prevIds: List<MessageId> = emptyList(),
    ) = dag.roomEvent(roomId, prevIds, RoomEventPayload.SelfRoomCreated().encode(), author, device)

    @Test
    fun ingest_genesesOfTwoOwnDevicesAndTheirMerge_areVerified() = runTest {
        val room = selfRoom()
        val minted = assertNotNull(engine.ensureDerivedGenesis(DerivedRoom.Self.of(dag.crypto, local)))
        val other = genesis(room)

        assertEquals(VerificationState.VERIFIED, dag.stateOf(other))
        val note = engine.append(room, MessageDraft.Text("note"))
        assertEquals(setOf(minted.messageId, other.messageId), note.prevIds.toSet())
    }

    @Test
    fun ingest_genesisUnderAnotherRoomId_isRejected() = runTest {
        assertEquals(VerificationState.REJECTED, dag.stateOf(genesis(RoomId(Uuid.random()))))
    }

    @Test
    fun ingest_genesisWithParents_isRejected() = runTest {
        val first = genesis(selfRoom())
        engine.ingest(first)

        assertEquals(VerificationState.REJECTED, dag.stateOf(genesis(selfRoom(), prevIds = listOf(first.messageId))))
    }

    @Test
    fun ingest_nodesOfAnotherAccount_areRejected() = runTest {
        val room = selfRoom()
        val first = genesis(room)
        val parents = listOf(first.messageId)
        val setting = RoomEventPayload.AccountSettingsSet(listOf(AccountSetting.FriendRequestCooldown(1)))
        val nodes = listOf<DagPayload>(
            genesis(room, peer, peerDevice),
            dag.text(room, parents, author = peer, device = peerDevice),
            dag.roomEvent(room, parents, setting.encode(), peer, peerDevice),
        )
        assertEquals(VerificationState.REJECTED, dag.stateOf(nodes.first()), "before the genesis")
        engine.ingest(first)

        nodes.forEach { assertEquals(VerificationState.REJECTED, dag.stateOf(it), it::class.simpleName) }
    }

    @Test
    fun ingest_nodesOfAnotherAccountWhileTheLocalOneIsUnknown_areRejected() = runTest {
        known = setOf(peer)
        val room = selfRoom()

        assertEquals(VerificationState.REJECTED, dag.stateOf(genesis(room, peer, peerDevice)))
        val text = dag.text(room, listOf(MessageId(Uuid.random())), author = peer, device = peerDevice)
        assertEquals(VerificationState.REJECTED, dag.stateOf(text))
    }

    @Test
    fun ingest_roomCreatedInASelfRoom_isRejected() = runTest {
        val created = RoomEventPayload.RoomCreated(listOf(local), "", RoomType.TEXT_CHANNEL, null)

        assertEquals(
            VerificationState.REJECTED,
            dag.stateOf(dag.roomEvent(selfRoom(), emptyList(), created.encode(), local, otherDevice)),
        )
    }

    @Test
    fun ensureDerivedGenesis_secondCallOrGenesisOfAnotherDevice_mintsNothing() = runTest {
        engine.ingest(genesis(selfRoom()))

        assertNull(engine.ensureDerivedGenesis(DerivedRoom.Self.of(dag.crypto, local)))
    }

    @Test
    fun ensureDerivedGenesis_whileProvisional_isRefused() = runTest {
        provisional = true

        assertFailsWith<DagException.LocalDeviceUnconfirmed> { engine.ensureDerivedGenesis(DerivedRoom.Self.of(dag.crypto, local)) }
    }

    @Test
    fun ensureDerivedGenesis_anotherAccountsRoom_fails() = runTest {
        assertFailsWith<IllegalArgumentException> { engine.ensureDerivedGenesis(DerivedRoom.Self.of(dag.crypto, peer)) }
    }

    @Test
    fun createRoom_selfType_fails() = runTest {
        assertFailsWith<IllegalArgumentException> { engine.createRoom(RoomCreatedDraft(setOf(local), "", RoomType.SELF)) }
    }
}
