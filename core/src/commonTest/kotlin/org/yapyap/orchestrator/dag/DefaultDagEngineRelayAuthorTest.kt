package org.yapyap.orchestrator.dag

import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.identity.IdentityReader
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.envelopes.RoomEventPayload
import org.yapyap.testfixtures.FakeLocalConfirmation
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.uuid.Uuid

/** A relay never authors room content (docs/modules/headless/plan.md §5): its room nodes are rejected, GLOBAL is not judged. */
class DefaultDagEngineRelayAuthorTest {
    private val local = AccountId("local")
    private val peer = AccountId("peer")
    private val localDevice = PeerId("local-device")
    private val peerDevice = PeerId("peer-device")
    private val peerRelay = PeerId("peer-relay")

    private val reader = object : IdentityReader by FakeLocalConfirmation() {
        override suspend fun getAllAccountIds(): Set<AccountId> = setOf(local, peer)
        override suspend fun getDeviceType(deviceId: PeerId): DeviceType? = when (deviceId) {
            peerRelay -> DeviceType.HEADLESS
            peerDevice, localDevice -> DeviceType.DESKTOP
            else -> null
        }
    }
    private val dag = DagHarness(local, localDevice, identityReader = reader, derivedRooms = true)

    @AfterTest
    fun closeDb() = dag.close()

    /** A room event when [event] is given, else a text. */
    private fun node(roomId: RoomId, device: PeerId, prevIds: List<MessageId>, event: RoomEventPayload? = null) =
        if (event != null) {
            dag.roomEvent(roomId, prevIds, event.encode(), author = peer, device = device)
        } else {
            dag.text(roomId, prevIds, author = peer, device = device)
        }

    @Test
    fun ingest_roomNodeByRelayDevice_rejected() = runTest {
        val room = RoomIds.directRoomId(dag.crypto, local, peer)
        val genesis = node(room, peerDevice, emptyList(), RoomEventPayload.RoomCreated(listOf(local, peer), "", RoomType.DIRECT, null))
        assertEquals(VerificationState.VERIFIED, dag.stateOf(genesis))

        assertEquals(VerificationState.REJECTED, dag.stateOf(node(room, peerRelay, listOf(genesis.messageId))))
        assertEquals(VerificationState.VERIFIED, dag.stateOf(node(room, peerDevice, listOf(genesis.messageId))))
    }

    @Test
    fun ingest_globalNodeByRelayDevice_leftToTheGlobalFold() = runTest {
        assertEquals(VerificationState.PENDING, dag.stateOf(node(RoomId.GLOBAL, peerRelay, listOf(MessageId(Uuid.random())))))
    }
}
