package org.yapyap.orchestrator.sync

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.persistence.ChatWorld
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SyncId
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.RoomEventPayload
import org.yapyap.protocol.envelopes.SyncPayload
import org.yapyap.routing.router.DeviceRole
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

class DefaultSyncPayloadProviderTest {

    private val world = ChatWorld()
    private val roomId = RoomId(Uuid.random())
    private val remoteAccount = AccountId("remote-account")

    private val config = MutableStateFlow(OrchestratorConfig())
    private val visibility = DefaultRoomVisibility(world.messages, world.rooms)
    private val provider = DefaultSyncPayloadProvider(world.messages, world.pendingSyncs, config, visibility)

    private var tick = 0L

    @AfterTest
    fun closeDb() = world.close()

    private fun textMsg(prevIds: List<MessageId>): DagPayload.Text =
        world.text(remoteAccount, prevIds, roomId, at = tick++)

    /** Stores [msg], its room made as a text channel with the remote account in it when it isn't there yet. */
    private suspend fun seed(msg: DagPayload) {
        room()
        world.store(msg)
    }

    private suspend fun room(type: RoomType = RoomType.TEXT_CHANNEL) {
        if (world.rooms.roomOf(roomId) != null) return
        world.addRoom(type, roomId)
        world.join(remoteAccount, roomId)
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
        world.addRoom(id = otherRoom)
        world.store(foreign)
        room()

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
            world.messages,
            world.pendingSyncs,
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
        seed(removal)
        val m2 = textMsg(prevIds = listOf(removal.messageId))
        seed(m2)
        world.remove(remoteAccount, removal.messageId, room = roomId)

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
        room(RoomType.DIRECT)
        val m0 = textMsg(prevIds = emptyList())
        val m1 = textMsg(prevIds = listOf(m0.messageId))
        val side = textMsg(prevIds = listOf(m0.messageId))
        seed(m0); seed(m1); seed(side)
        val block = removalMsg(prevIds = listOf(m1.messageId))
        seed(block)
        val after = textMsg(prevIds = listOf(block.messageId))
        seed(after)
        world.remove(remoteAccount, block.messageId, room = roomId)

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
        room(RoomType.DIRECT)
        val m0 = textMsg(prevIds = emptyList())
        seed(m0)
        val block = removalMsg(prevIds = listOf(m0.messageId))
        seed(block)
        world.remove(remoteAccount, block.messageId, room = roomId)

        val result = provider.serveSync(
            syncRequest(missingIds = listOf(block.messageId), knownIds = emptyList()),
            remoteAccount, DeviceRole.USER,
        )

        assertTrue(result.isEmpty())
    }

    @Test
    fun removedMemberOfATextRoom_isNotServedASiblingBranchAfterTheRemoval() = runTest {
        val m0 = textMsg(prevIds = emptyList())
        seed(m0)
        val removal = removalMsg(prevIds = listOf(m0.messageId))
        seed(removal)
        val sibling = textMsg(prevIds = listOf(m0.messageId))
        seed(sibling)
        world.remove(remoteAccount, removal.messageId, room = roomId)

        val result = provider.serveSync(
            syncRequest(missingIds = listOf(sibling.messageId), knownIds = emptyList()),
            remoteAccount, DeviceRole.USER,
        )

        assertEquals(setOf(m0.messageId, removal.messageId), result.map { it.messageId }.toSet())
    }

    private fun removalMsg(prevIds: List<MessageId>): DagPayload.RoomEvent = world.roomEvent(
        remoteAccount,
        prevIds,
        roomId,
        RoomEventPayload.MemberRemove(remoteAccount, null).encode(),
        at = tick++,
    )
}
