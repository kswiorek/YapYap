package org.yapyap.orchestrator.dag

import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.orchestrator.identity.IdentityReader
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.RoomEventPayload
import org.yapyap.testfixtures.FakeCausalHoldRepository
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.FakeIdentityResolver
import org.yapyap.testfixtures.FakeMessageRepository
import org.yapyap.testfixtures.FakeRoomRepository
import org.yapyap.testfixtures.FakeSignatureProvider
import org.yapyap.testfixtures.InMemoryIdentityStore
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.uuid.Uuid

/** A relay never authors room content (docs/modules/headless/plan.md §5): its room nodes are rejected, GLOBAL is not judged. */
class DefaultDagEngineRelayAuthorTest {
    private val crypto = DefaultCryptoProvider()
    private val local = AccountId("local")
    private val peer = AccountId("peer")
    private val localDevice = PeerId("local-device")
    private val peerDevice = PeerId("peer-device")
    private val peerRelay = PeerId("peer-relay")

    private val messageRepo = FakeMessageRepository()
    private val clock = FakeClock(epochSeconds(1_000_000L))
    private val reader = object : IdentityReader by InMemoryIdentityStore() {
        override suspend fun getAllAccountIds(): Set<AccountId> = setOf(local, peer)
        override suspend fun isDeviceProvisional(deviceId: PeerId): Boolean = false
        override suspend fun getDeviceType(deviceId: PeerId): DeviceType? = when (deviceId) {
            peerRelay -> DeviceType.HEADLESS
            peerDevice, localDevice -> DeviceType.DESKTOP
            else -> null
        }
    }
    private val engine = DefaultDagEngine(
        messageRepository = messageRepo,
        causalHoldRepository = FakeCausalHoldRepository(messageRepo),
        roomRepository = FakeRoomRepository(),
        directRooms = DefaultDirectRooms(reader, FakeIdentityResolver(local, localDevice), crypto),
        identityReader = reader,
        localIdentity = FakeIdentityResolver(local, localDevice),
        signatureProvider = FakeSignatureProvider(),
        cryptoProvider = crypto,
        clock = clock,
    )

    private fun node(roomId: RoomId, device: PeerId, prevIds: List<MessageId>, event: RoomEventPayload? = null) =
        if (event != null) {
            DagPayload.RoomEvent(
                messageId = MessageId(Uuid.random()),
                roomId = roomId,
                senderAccountId = peer,
                authorDeviceId = device,
                prevIds = prevIds,
                createdAt = clock.now(),
                eventBytes = event.encode(),
                authorSignature = byteArrayOf(0x01),
            )
        } else {
            DagPayload.Text(
                messageId = MessageId(Uuid.random()),
                roomId = roomId,
                senderAccountId = peer,
                authorDeviceId = device,
                authorSignature = byteArrayOf(0x01),
                prevIds = prevIds,
                createdAt = clock.now(),
                text = "hi",
            )
        }

    private suspend fun stateOf(payload: DagPayload): VerificationState? =
        engine.ingest(payload)?.verificationState ?: messageRepo.findById(payload.messageId)?.verificationState

    @Test
    fun ingest_roomNodeByRelayDevice_rejected() = runTest {
        val room = RoomIds.directRoomId(crypto, local, peer)
        val genesis = node(room, peerDevice, emptyList(), RoomEventPayload.RoomCreated(listOf(local, peer), "", RoomType.DIRECT, null))
        assertEquals(VerificationState.VERIFIED, stateOf(genesis))

        assertEquals(VerificationState.REJECTED, stateOf(node(room, peerRelay, listOf(genesis.messageId))))
        assertEquals(VerificationState.VERIFIED, stateOf(node(room, peerDevice, listOf(genesis.messageId))))
    }

    @Test
    fun ingest_globalNodeByRelayDevice_leftToTheGlobalFold() = runTest {
        assertEquals(VerificationState.PENDING, stateOf(node(RoomId.GLOBAL, peerRelay, listOf(MessageId(Uuid.random())))))
    }
}
