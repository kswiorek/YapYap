package org.yapyap.orchestrator.sync

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SyncId
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.RoomEventPayload
import org.yapyap.protocol.envelopes.SyncPayload
import org.yapyap.routing.message.FakePendingSyncRepository
import org.yapyap.routing.router.DeviceRole
import org.yapyap.testfixtures.FakeMessageRepository
import org.yapyap.testfixtures.FakeRoomRepository
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlin.uuid.Uuid

class DefaultSyncPayloadProviderTest {

    private val roomId = RoomId(Uuid.random())
    private val remoteAccount = AccountId("remote-account")
    private val remoteDevice = PeerId("remote-device")

    private val messageRepo = FakeMessageRepository()
    private val config = MutableStateFlow(OrchestratorConfig())
    private val roomRepo = FakeRoomRepository(
        mapOf(roomId to listOf(remoteAccount)),
        mapOf(remoteAccount to listOf(remoteDevice)),
    )
    private val visibility = DefaultRoomVisibility(messageRepo, roomRepo)
    private val provider = DefaultSyncPayloadProvider(messageRepo, FakePendingSyncRepository(), config, visibility)

    private var tick = 0L

    private fun textMsg(
        prevIds: List<MessageId>,
        createdAt: Instant = epochSeconds(tick++),
    ): DagPayload.Text =
        DagPayload.Text(
            messageId = MessageId(Uuid.random()),
            roomId = roomId,
            senderAccountId = remoteAccount,
            authorDeviceId = remoteDevice,
            authorSignature = byteArrayOf(1),
            prevIds = prevIds,
            createdAt = createdAt,
            text = "m",
        )

    private suspend fun seed(msg: DagPayload.Text) {
        messageRepo.insert(
            msg,
            isOrphaned = false,
            ancestryComplete = true,
            verificationState = VerificationState.VERIFIED
        )
    }

    private fun syncRequest(missingIds: List<MessageId>, knownIds: List<MessageId>): SyncPayload.Request =
        SyncPayload.Request(
            roomId = roomId,
            syncId = SyncId(Uuid.random()),
            missingIds = missingIds,
            knownIds = knownIds,
        )

    @Test
    fun servesTargetPlusAncestryDownToKnownIds_parentsBeforeChildren() = runTest {
        val m0 = textMsg(prevIds = emptyList())
        val m1 = textMsg(prevIds = listOf(m0.messageId))
        val m2 = textMsg(prevIds = listOf(m1.messageId))
        seed(m0); seed(m1); seed(m2)

        val result =
            provider.serveSync(
                syncRequest(missingIds = listOf(m2.messageId), knownIds = listOf(m0.messageId)),
                remoteAccount, DeviceRole.USER
            )

        assertEquals(listOf(m1.messageId, m2.messageId), result.map { it.messageId })
    }

    @Test
    fun relayRequester_roomOtherThanGlobal_servedNothing() = runTest {
        val m0 = textMsg(prevIds = emptyList())
        seed(m0)

        val result = provider.serveSync(syncRequest(missingIds = listOf(m0.messageId), knownIds = emptyList()), remoteAccount, DeviceRole.RELAY)

        assertEquals(emptyList(), result)
    }

    @Test
    fun stopsAtKnownFrontier_servesOnlyAboveIt() = runTest {
        val m0 = textMsg(prevIds = emptyList())
        val m1 = textMsg(prevIds = listOf(m0.messageId))
        val m2 = textMsg(prevIds = listOf(m1.messageId))
        seed(m0); seed(m1); seed(m2)

        val result =
            provider.serveSync(
                syncRequest(missingIds = listOf(m2.messageId), knownIds = listOf(m1.messageId)),
                remoteAccount, DeviceRole.USER
            )

        assertEquals(listOf(m2.messageId), result.map { it.messageId })
    }

    @Test
    fun emptyKnownIds_servesDownToGenesis() = runTest {
        val m0 = textMsg(prevIds = emptyList())
        val m1 = textMsg(prevIds = listOf(m0.messageId))
        val m2 = textMsg(prevIds = listOf(m1.messageId))
        seed(m0); seed(m1); seed(m2)

        val result =
            provider.serveSync(
                syncRequest(missingIds = listOf(m2.messageId), knownIds = emptyList()),
                remoteAccount,
                DeviceRole.USER,
            )

        assertEquals(listOf(m0.messageId, m1.messageId, m2.messageId), result.map { it.messageId })
    }

    @Test
    fun branchParents_bothLandBeforeChild() = runTest {
        val m0 = textMsg(prevIds = emptyList())
        val m1 = textMsg(prevIds = listOf(m0.messageId))
        val m2 = textMsg(prevIds = listOf(m0.messageId))
        val m3 = textMsg(prevIds = listOf(m1.messageId, m2.messageId))
        seed(m0); seed(m1); seed(m2); seed(m3)

        val result =
            provider.serveSync(
                syncRequest(missingIds = listOf(m3.messageId), knownIds = listOf(m0.messageId)),
                remoteAccount, DeviceRole.USER
            )

        val ids = result.map { it.messageId }
        assertEquals(3, ids.size)
        assertEquals(m3.messageId, ids.last())
        assertTrue(ids.subList(0, 2).toSet() == setOf(m1.messageId, m2.messageId))
    }

    @Test
    fun unknownTarget_returnsEmptyList() = runTest {
        val result =
            provider.serveSync(
                syncRequest(missingIds = listOf(MessageId(Uuid.random())), knownIds = emptyList()),
                remoteAccount, DeviceRole.USER
            )

        assertTrue(result.isEmpty())
    }

    @Test
    fun otherRoomMessages_areSkipped() = runTest {
        val otherRoom = RoomId(Uuid.random())
        val foreign = textMsg(prevIds = emptyList()).copy(roomId = otherRoom)
        seed(foreign)

        val result = provider.serveSync(
            syncRequest(missingIds = listOf(foreign.messageId), knownIds = emptyList()),
            remoteAccount, DeviceRole.USER
        )

        assertTrue(result.isEmpty())
    }

    @Test
    fun ownGaps_yieldNothingWithoutBlockingTheRest() = runTest {
        // The responder is missing m1 itself: m2 is still served (its absent parent
        // simply yields nothing), and the requester re-chases m1 elsewhere.
        val m0 = textMsg(prevIds = emptyList())
        val m2 = textMsg(prevIds = listOf(MessageId(Uuid.random())))
        seed(m0); seed(m2)

        val result =
            provider.serveSync(
                syncRequest(missingIds = listOf(m2.messageId), knownIds = listOf(m0.messageId)),
                remoteAccount, DeviceRole.USER
            )

        assertEquals(listOf(m2.messageId), result.map { it.messageId })
    }

    @Test
    fun respectsMaxMessagesLimit() = runTest {
        val m0 = textMsg(prevIds = emptyList())
        val m1 = textMsg(prevIds = listOf(m0.messageId))
        val m2 = textMsg(prevIds = listOf(m1.messageId))
        val m3 = textMsg(prevIds = listOf(m2.messageId))
        seed(m0); seed(m1); seed(m2); seed(m3)

        val limitedProvider = DefaultSyncPayloadProvider(
            messageRepo,
            FakePendingSyncRepository(),
            MutableStateFlow(OrchestratorConfig(syncMaxMessages = 2)),
            visibility,
        )
        val result = limitedProvider.serveSync(
            syncRequest(missingIds = listOf(m3.messageId), knownIds = emptyList()),
            remoteAccount, DeviceRole.USER
        )

        assertEquals(2, result.size)
    }

    @Test
    fun nonMember_returnsEmptyList() = runTest {
        val m0 = textMsg(prevIds = emptyList())
        seed(m0)
        val outsider = AccountId("outsider-account")

        val result = provider.serveSync(
            syncRequest(missingIds = listOf(m0.messageId), knownIds = emptyList()),
            outsider, DeviceRole.USER
        )

        assertTrue(result.isEmpty())
    }

    @Test
    fun removedMember_servedOnlyUpToRemoval() = runTest {
        val m0 = textMsg(prevIds = emptyList())
        val m1 = textMsg(prevIds = listOf(m0.messageId))
        seed(m0); seed(m1)
        // Member-era removal node, then post-removal content the requester must never see.
        val removal = removalMsg(prevIds = listOf(m1.messageId))
        messageRepo.insert(
            removal,
            isOrphaned = false,
            ancestryComplete = true,
            verificationState = VerificationState.VERIFIED,
        )
        val m2 = textMsg(prevIds = listOf(removal.messageId))
        seed(m2)
        roomRepo.upsertMember(
            roomId,
            remoteAccount,
            RoomMemberRole.MEMBER,
            RoomMemberStatus.REMOVED,
            removal.messageId,
        )

        val result = provider.serveSync(
            syncRequest(missingIds = listOf(m2.messageId), knownIds = emptyList()),
            remoteAccount, DeviceRole.USER,
        )

        // The removal event itself plus member-era history serve; post-removal content does not.
        assertEquals(
            setOf(m0.messageId, m1.messageId, removal.messageId),
            result.map { it.messageId }.toSet(),
        )
    }

    @Test
    fun blockedAccountOfADirectRoom_servedEverythingButTheBlockAndItsDescendants() = runTest {
        roomRepo.ensureRoomExists(roomId, RoomType.DIRECT, "")
        val m0 = textMsg(prevIds = emptyList())
        val m1 = textMsg(prevIds = listOf(m0.messageId))
        val side = textMsg(prevIds = listOf(m0.messageId))
        seed(m0); seed(m1); seed(side)
        val block = removalMsg(prevIds = listOf(m1.messageId))
        messageRepo.insert(
            block,
            isOrphaned = false,
            ancestryComplete = true,
            verificationState = VerificationState.VERIFIED,
        )
        val after = textMsg(prevIds = listOf(block.messageId))
        seed(after)
        roomRepo.upsertMember(roomId, remoteAccount, RoomMemberRole.MEMBER, RoomMemberStatus.REMOVED, block.messageId)

        val result = provider.serveSync(
            syncRequest(
                missingIds = listOf(after.messageId, block.messageId, m1.messageId, side.messageId),
                knownIds = emptyList(),
            ),
            remoteAccount, DeviceRole.USER,
        )

        assertEquals(setOf(m0.messageId, m1.messageId, side.messageId), result.map { it.messageId }.toSet())
    }

    @Test
    fun blockedAccountOfADirectRoom_blockNodeAsTheOnlyTarget_returnsEmptyList() = runTest {
        roomRepo.ensureRoomExists(roomId, RoomType.DIRECT, "")
        val m0 = textMsg(prevIds = emptyList())
        seed(m0)
        val block = removalMsg(prevIds = listOf(m0.messageId))
        messageRepo.insert(
            block,
            isOrphaned = false,
            ancestryComplete = true,
            verificationState = VerificationState.VERIFIED,
        )
        roomRepo.upsertMember(roomId, remoteAccount, RoomMemberRole.MEMBER, RoomMemberStatus.REMOVED, block.messageId)

        val result = provider.serveSync(
            syncRequest(missingIds = listOf(block.messageId), knownIds = emptyList()),
            remoteAccount, DeviceRole.USER,
        )

        assertTrue(result.isEmpty())
    }

    @Test
    fun removedMemberOfATextRoom_isNotServedASiblingBranchAfterTheRemoval() = runTest {
        roomRepo.ensureRoomExists(roomId, RoomType.TEXT_CHANNEL, "general")
        val m0 = textMsg(prevIds = emptyList())
        seed(m0)
        val removal = removalMsg(prevIds = listOf(m0.messageId))
        messageRepo.insert(
            removal,
            isOrphaned = false,
            ancestryComplete = true,
            verificationState = VerificationState.VERIFIED,
        )
        val sibling = textMsg(prevIds = listOf(m0.messageId))
        seed(sibling)
        roomRepo.upsertMember(
            roomId, remoteAccount, RoomMemberRole.MEMBER, RoomMemberStatus.REMOVED, removal.messageId,
        )

        val result = provider.serveSync(
            syncRequest(missingIds = listOf(sibling.messageId), knownIds = emptyList()),
            remoteAccount, DeviceRole.USER,
        )

        assertEquals(setOf(m0.messageId, removal.messageId), result.map { it.messageId }.toSet())
    }

    private fun removalMsg(prevIds: List<MessageId>): DagPayload.RoomEvent =
        DagPayload.RoomEvent(
            messageId = MessageId(Uuid.random()),
            roomId = roomId,
            senderAccountId = remoteAccount,
            authorDeviceId = remoteDevice,
            authorSignature = byteArrayOf(1),
            prevIds = prevIds,
            createdAt = epochSeconds(tick++),
            eventBytes = RoomEventPayload.MemberRemove(remoteAccount, null).encode(),
        )
}
