package org.yapyap.orchestrator.read

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.dag.IngestResult
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.runtime.message.ReadPosition
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.ReadStatePayload
import org.yapyap.routing.message.FakeInboundMessagePipeline
import org.yapyap.routing.message.FakePendingSyncRepository
import org.yapyap.testfixtures.FakeDagEngine
import org.yapyap.testfixtures.FakeIdentityResolver
import org.yapyap.testfixtures.FakeMessageRepository
import org.yapyap.testfixtures.FakeRoomRepository
import org.yapyap.testfixtures.InMemoryReadTipStore
import org.yapyap.testfixtures.NoopGlobalEventProjector
import org.yapyap.testfixtures.NoopRoomEventProjector
import org.yapyap.testfixtures.RecordingReadStateCarrier
import org.yapyap.testfixtures.RecordingSyncCoordinator
import org.yapyap.testfixtures.SyncRequest
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.testfixtures.readTracker

@OptIn(ExperimentalCoroutinesApi::class)
class ReadTrackerTest {
    private val me = AccountId("me")
    private val alice = AccountId("alice")
    private val room = RoomId(Uuid.random())
    private val messages = FakeMessageRepository()
    private val rooms = FakeRoomRepository(mapOf(room to listOf(me, alice)))
    private val pipeline = FakeInboundMessagePipeline()
    private val pendingSyncs = FakePendingSyncRepository()
    private val syncs = RecordingSyncCoordinator()
    private val carrier = RecordingReadStateCarrier()
    private val config = OrchestratorConfig(unreadMaxWalk = 100)
    private val store = InMemoryReadTipStore()
    private val positions = ReadPositions(store, UnreadWalk(messages, MutableStateFlow(config)))
    private var joinedAt: MessageId? = null
    private var deviceAddedAt: Instant? = null

    init {
        messages.roomRepository = rooms
    }

    private val tracker = readTracker(
        messages, rooms, FakeIdentityResolver(me, PeerId("my-device")), positions, pipeline, FakeDagEngine(),
        roomEvents = object : NoopRoomEventProjector() {
            override suspend fun admissionOf(roomId: RoomId, account: AccountId): MessageId? = joinedAt
        },
        globalEvents = object : NoopGlobalEventProjector() {
            override suspend fun deviceAddedAt(deviceId: PeerId): Instant? = this@ReadTrackerTest.deviceAddedAt
        },
        pendingSyncs = pendingSyncs,
        syncCoordinator = syncs,
        messageCarrier = carrier,
        config = config,
    )

    private fun message(
        at: Long,
        parents: List<MessageId> = emptyList(),
        from: AccountId = alice,
        threadRoot: MessageId? = null,
    ) = DagPayload.Text(
        messageId = MessageId(Uuid.random()),
        roomId = room,
        senderAccountId = from,
        prevIds = parents,
        createdAt = epochSeconds(at),
        text = "at $at",
        threadRoot = threadRoot,
        authorDeviceId = PeerId("author"),
        authorSignature = byteArrayOf(1),
    )

    /** Stores [payload] the way ingest would, telling the pipeline's followers. */
    private suspend fun TestScope.hold(payload: DagPayload.Text, complete: Boolean = true): MessageId {
        messages.insert(payload, isOrphaned = !complete, ancestryComplete = complete, VerificationState.VERIFIED)
        pipeline.emit(IngestResult.Inserted(payload))
        runCurrent()
        return payload.messageId
    }

    private fun TestScope.start() {
        tracker.start(backgroundScope)
        runCurrent()
    }

    private fun unreadCount(): Int = tracker.unread.value.orEmpty()[room]?.count ?: 0

    private suspend fun TestScope.receive(tip: MessageId) {
        positions.receive(ReadStatePayload(listOf(ReadStatePayload.RoomTips(room, listOf(tip)))))
        runCurrent()
    }

    @Test
    fun unread_messageFromSomeoneElse_countsUntilTheRoomIsRead() = runTest {
        start()
        val first = hold(message(100))
        val second = hold(message(200, listOf(first)))
        assertEquals(2, unreadCount())
        assertEquals(first, tracker.unread.value?.get(room)?.first)

        tracker.markRead(room)
        runCurrent()

        assertNull(tracker.unread.value?.get(room))
        assertEquals(ReadPosition(setOf(second), emptySet()), store.position(room).position)
    }

    @Test
    fun unread_ownMessage_doesNotCount() = runTest {
        start()
        hold(message(100, from = me))
        assertEquals(0, unreadCount())
    }

    @Test
    fun unread_onlyThreadReplies_haveNoFirstInTheMainChat() = runTest {
        start()
        val root = hold(message(100))
        tracker.markRead(room)
        hold(message(200, listOf(root), threadRoot = root))
        assertEquals(1, unreadCount())
        assertNull(tracker.unread.value?.get(room)?.first)
    }

    @Test
    fun unread_lateMessageWithAnOldTimestamp_counts() = runTest {
        start()
        val base = hold(message(100_000))
        hold(message(200_000, listOf(base)))
        tracker.markRead(room)
        runCurrent()

        val late = hold(message(100_001, listOf(base)))

        assertEquals(listOf(late), tracker.unreadMessages(room, ReadPosition.NOTHING).messages.map { it.messageId })
    }

    @Test
    fun unread_messageDatedBeforeItsParent_isCoveredLikeAnyAncestor() = runTest {
        start()
        val parent = hold(message(300))
        val child = hold(message(100, listOf(parent)))
        receive(child)
        assertEquals(0, unreadCount())
    }

    @Test
    fun unread_concurrentBranches_onlyTheReadOneIsCovered() = runTest {
        start()
        val base = hold(message(100))
        val left = hold(message(200, listOf(base)))
        val right = hold(message(300, listOf(base)))
        receive(left)
        assertEquals(listOf(right), tracker.unreadMessages(room, ReadPosition.NOTHING).messages.map { it.messageId })
    }

    @Test
    fun unread_walkBoundHit_callsTheRestUnread() = runTest {
        start()
        var tip = hold(message(0))
        tracker.markRead(room)
        repeat(150) { tip = hold(message(it + 1L, listOf(tip))) }
        assertEquals(100, unreadCount())
    }

    @Test
    fun unread_readOrphan_staysReadWhileItsLateParentCounts() = runTest {
        start()
        val base = hold(message(100))
        val parent = message(200, listOf(base))
        val orphan = hold(message(300, listOf(parent.messageId)), complete = false)
        tracker.markRead(room)
        runCurrent()
        assertEquals(0, unreadCount())
        assertEquals(ReadPosition(setOf(base), setOf(orphan)), store.position(room).position)

        hold(parent)

        assertEquals(parent.messageId, tracker.unread.value?.get(room)?.first)
        assertEquals(1, unreadCount())
    }

    @Test
    fun unread_whatCameBeforeTheJoin_isRead() = runTest {
        val before = hold(message(100))
        val join = hold(message(200, listOf(before)))
        joinedAt = join
        start()
        hold(message(300, listOf(join)))
        assertEquals(1, unreadCount())
    }

    @Test
    fun unread_firstMessageOfANewDm_counts() = runTest {
        start()
        val genesis = hold(message(100))
        joinedAt = genesis
        hold(message(200, listOf(genesis)))
        assertEquals(1, unreadCount())
    }

    @Test
    fun unread_newDevice_countsOlderMessagesOnlyOnceAnotherDeviceSaidWhatIsRead() = runTest {
        deviceAddedAt = epochSeconds(1_000)
        val old = hold(message(100))
        val older = hold(message(200, listOf(old)))
        start()
        assertEquals(0, unreadCount())
        // Reading here says nothing about what was read before this device came.
        tracker.markRead(room)
        runCurrent()
        val branch = hold(message(300, listOf(old)))
        assertEquals(0, unreadCount())

        receive(older)

        assertEquals(branch, tracker.unread.value?.get(room)?.first)
    }

    @Test
    fun receive_inEitherOrder_givesTheSamePosition() = runTest {
        val base = hold(message(100))
        val left = hold(message(200, listOf(base)))
        val right = hold(message(300, listOf(base)))
        val other = InMemoryReadTipStore()
        val otherPositions = ReadPositions(other, UnreadWalk(messages, MutableStateFlow(config)))
        fun state(tip: MessageId) = ReadStatePayload(listOf(ReadStatePayload.RoomTips(room, listOf(tip))))

        listOf(base, left, right).forEach { positions.receive(state(it)) }
        listOf(right, base, left, right).forEach { otherPositions.receive(state(it)) }

        assertEquals(setOf(left, right), store.position(room).position.tips)
        assertEquals(store.position(room), other.position(room))
    }

    @Test
    fun receive_unknownTip_isKeptAndRequestedFromTheOwnAccount() = runTest {
        start()
        val base = hold(message(100))
        val newest = message(200, listOf(base))
        receive(newest.messageId)

        assertEquals(listOf(SyncRequest(room, listOf(newest.messageId), null, setOf(me))), syncs.requests)

        hold(newest)
        assertEquals(0, unreadCount())
    }

    @Test
    fun receive_globalRoom_isIgnored() = runTest {
        positions.receive(ReadStatePayload(listOf(ReadStatePayload.RoomTips(RoomId.GLOBAL, listOf(MessageId(Uuid.random()))))))
        assertTrue(store.positions().isEmpty())
    }

    @Test
    fun start_storedUnknownTip_isRequestedAgain() = runTest {
        val missing = MessageId(Uuid.random())
        store.replace(room, StoredReadPosition(ReadPosition(setOf(missing), emptySet()), baselineKnown = true))
        start()
        assertEquals(listOf(missing), syncs.requests.single().tips)
    }

    @Test
    fun markRead_goesSoonToLinkedDevicesAndAtTheStopToAll() = runTest {
        start()
        val tip = hold(message(100))
        tracker.markRead(room)
        runCurrent()
        assertTrue(carrier.sent.isEmpty())

        advanceTimeBy(config.readStateSendDelay + 1.seconds)
        runCurrent()
        assertEquals(listOf(true), carrier.sent.map { it.linkedOnly })
        assertEquals(listOf(tip), carrier.sent.single().state.rooms.single().tips)

        tracker.stop()
        assertEquals(listOf(true, false), carrier.sent.map { it.linkedOnly })
        assertEquals(1, carrier.settled)
    }

    @Test
    fun markRead_nothingNew_sendsNothing() = runTest {
        start()
        hold(message(100))
        tracker.markRead(room)
        assertTrue(tracker.sendOwed())
        tracker.markRead(room)
        assertEquals(false, tracker.sendOwed())
        assertEquals(1, carrier.sent.size)
    }

    @Test
    fun receive_isNotSentOn() = runTest {
        start()
        receive(hold(message(100)))
        advanceTimeBy(10.seconds)
        tracker.stop()
        assertTrue(carrier.sent.isEmpty())
        assertEquals(0, carrier.settled)
    }

    @Test
    fun ownDeviceLinks_getTheWholeStateOnce() = runTest {
        start()
        hold(message(100))
        receive(messages.findHeldTips(room).single().payload.messageId)
        carrier.ownDeviceLinks.emit(Unit)
        carrier.ownDeviceLinks.emit(Unit)
        advanceTimeBy(10.seconds)
        assertEquals(1, carrier.sent.size)
        assertTrue(carrier.sent.single().linkedOnly)
    }

    @Test
    fun unreadMessages_beyondAPosition_returnsOnlyWhatCameAfterIt() = runTest {
        start()
        val first = hold(message(100))
        val seen = tracker.unreadMessages(room, ReadPosition.NOTHING)
        assertEquals(listOf(first), seen.messages.map { it.messageId })

        val second = hold(message(200, listOf(first)))
        val next = tracker.unreadMessages(room, seen.position)

        assertEquals(listOf(second), next.messages.map { it.messageId })
        assertTrue(tracker.unreadMessages(room, next.position).messages.isEmpty())
        assertEquals(2, unreadCount())
    }

    @Test
    fun missingNewest_followsThePendingSyncs() = runTest {
        start()
        assertTrue(tracker.missingNewest.value.isEmpty())
        pendingSyncs.missingNewest = setOf(room)
        pendingSyncs.changes.emit(Unit)
        runCurrent()
        assertEquals(setOf(room), tracker.missingNewest.value)
    }
}
