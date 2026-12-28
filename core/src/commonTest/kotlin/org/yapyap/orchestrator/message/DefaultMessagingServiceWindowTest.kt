package org.yapyap.orchestrator.message

import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import org.yapyap.orchestrator.dag.MessageDraft
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.runtime.message.Message
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.orchestrator.runtime.message.MessageEvent
import org.yapyap.orchestrator.runtime.message.SendMessageResult
import org.yapyap.orchestrator.store.Gap
import org.yapyap.persistence.FixtureDevicePeerId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.RoomEventPayload
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

/** Open room and thread windows: paging, anchors, live updates and incoming events. */
class DefaultMessagingServiceWindowTest {
    @Test
    fun openRoom_loadsInitialPage() = messagingTest {
        // Pre-seed two messages in the DAG (distinct timestamps for a deterministic order).
        dagEngine.append(roomId, MessageDraft.Text("msg-1"))
        passTime(1L.seconds)
        dagEngine.append(roomId, MessageDraft.Text("msg-2"))

        val window = service.openRoom(roomId, initialPageSize = 100)
        advanceUntilIdle()

        val items = window.displayItems.value
        assertEquals(2, items.size)
        // Oldest -> newest rendering.
        assertTrue(items[0] is MessageDisplayItem.Text)
        assertEquals("msg-1", (items[0] as MessageDisplayItem.Text).text)
        assertTrue(items[1] is MessageDisplayItem.Text)
        assertEquals("msg-2", (items[1] as MessageDisplayItem.Text).text)
        window.close()
    }

    @Test
    fun incomingMessage_updatesOpenWindow_withSenderTimestamp() = messagingTest {
        val msg1Uuid = MessageId(Uuid.random())

        val window = service.openRoom(roomId, initialPageSize = 100)
        advanceUntilIdle()

        // Structural genesis rule: only RoomCreated may have empty prevIds.
        // Seed a local base so the remote message has a resolvable parent.
        val base = dagEngine.append(roomId, MessageDraft.Text("base"))
        val remoteTimestamp = epochSeconds(1_000_500L)
        val incoming = incomingText("hello from remote", listOf(base.messageId), id = msg1Uuid, tick = remoteTimestamp.epochSeconds)
        receive(incoming)
        advanceUntilIdle()

        val items = window.displayItems.value
        assertEquals(1, items.size)
        val item = items[0]
        assertEquals(remoteAccount, item.accountId)
        // Sender's composition timestamp is preserved, not the receiver's time.
        assertEquals(remoteTimestamp, item.timestamp)
    }

    @Test
    fun incomingOutOfOrderMessage_showsGapIndicator() = messagingTest {
        val msg1Uuid = MessageId(Uuid.random())
        val prevUuid = MessageId(Uuid.random())

        val window = service.openRoom(roomId, initialPageSize = 100)
        advanceUntilIdle()

        val orphan = incomingText("i am orphaned", listOf(prevUuid), id = msg1Uuid)
        receive(orphan)
        advanceUntilIdle()

        val items = window.displayItems.value
        assertEquals(2, items.size)
        // The gap stands for the missing predecessor, so it comes before the orphan.
        assertTrue(items[0] is MessageDisplayItem.Gap)
        assertTrue(items[1] is MessageDisplayItem.Text)
        assertEquals(listOf(prevUuid), (items[0] as MessageDisplayItem.Gap).missingPrevIds)
    }

    @Test
    fun gapClosure_removesGapFromWindow() = messagingTest {
        val msg1Uuid = MessageId(Uuid.random())
        val prevUuid = MessageId(Uuid.random())

        val window = service.openRoom(roomId, initialPageSize = 100)
        advanceUntilIdle()

        // Structural genesis rule: the missing parent itself needs a parent.
        val base = dagEngine.append(roomId, MessageDraft.Text("base"))
        // Orphan arrives.
        val orphan = incomingText("waiting", listOf(prevUuid), id = msg1Uuid, tick = 1_000_500L)
        receive(orphan)
        advanceUntilIdle()

        assertEquals(2, window.displayItems.value.size)
        assertTrue(window.displayItems.value.any { it is MessageDisplayItem.Gap })

        // The previously-missing message arrives.
        val missing = incomingText("i am the prev", listOf(base.messageId), id = prevUuid, tick = 1_000_400L)
        receive(missing)
        advanceUntilIdle()

        val items = window.displayItems.value
        assertEquals(2, items.size)
        assertEquals(0, items.count { it is MessageDisplayItem.Gap })
        // Both are text items now.
        assertTrue(items.all { it is MessageDisplayItem.Text })
        // Older first: missing (createdAt=1_000_400) then orphan (1_000_500).
        assertEquals("i am the prev", (items[0] as MessageDisplayItem.Text).text)
        assertEquals("waiting", (items[1] as MessageDisplayItem.Text).text)
    }

    @Test
    fun newMessage_ofAnyAccount_emitsEvent() = messagingTest {
        val msg1Uuid = MessageId(Uuid.random())
        val msg2Uuid = MessageId(Uuid.random())

        val received = mutableListOf<MessageEvent>()
        val collectorJob = backgroundScope.launch { service.messageEvents.collect { received.add(it) } }
        advanceUntilIdle()

        // Structural genesis rule: only RoomCreated may have empty prevIds.
        val base = dagEngine.append(roomId, MessageDraft.Text("base"))
        val remoteIncoming = incomingText("hi from remote", listOf(base.messageId), id = msg1Uuid)
        receive(remoteIncoming)
        advanceUntilIdle()

        assertEquals(1, received.size)
        assertEquals(roomId, received[0].roomId)
        assertEquals(remoteAccount, received[0].senderAccountId)
        val item = received[0].item
        assertEquals("hi from remote", assertIs<MessageDisplayItem.Text>(item).text)
        assertEquals(msg1Uuid, item.messageId)

        // From another device of ours: an event too, the room's preview changes with it.
        received.clear()
        val selfIncoming = incomingText("from me", listOf(msg1Uuid), sender = localAccount, id = msg2Uuid)
        receive(selfIncoming)
        advanceUntilIdle()
        assertEquals(listOf(msg2Uuid), received.map { it.item.messageId })

        collectorJob.cancel()
    }

    @Test
    fun sendMessage_text_emitsEventWithThePreviewReady() = messagingTest {
        dagEngine.append(roomId, MessageDraft.Text("base"))
        passTime(1L.seconds)
        val previews = mutableListOf<MessageDisplayItem?>()
        val collectorJob = backgroundScope.launch {
            service.messageEvents.collect { previews += service.roomPreview(it.roomId)?.item }
        }
        advanceUntilIdle()

        assertIs<SendMessageResult.Sent>(service.sendMessage(roomId, Message("mine")))
        advanceUntilIdle()

        assertEquals("mine", assertIs<MessageDisplayItem.Text>(previews.single()).text)
        collectorJob.cancel()
    }

    @Test
    fun incomingMessage_hiddenAuthor_emitsNoEvent() = messagingTest {
        // Negative test (d3): a stranger-injection message is stored but the
        // author has no member row, so the emit-side policy filter must
        // suppress the notification — the event carries content, so the
        // filter (not contentlessness) is the enforcement.

        val received = mutableListOf<MessageEvent>()
        val collectorJob = backgroundScope.launch { service.messageEvents.collect { received.add(it) } }
        advanceUntilIdle()

        val base = dagEngine.append(roomId, MessageDraft.Text("base"))
        receive(
            incomingText("stranger smuggles", listOf(base.messageId), sender = stranger)
        )
        advanceUntilIdle()

        // Stored (it went through the whole path) but never notified.
        assertTrue(stored().any { it.senderAccountId == stranger })
        assertTrue(world.messages.findAllInRoom(roomId).none { it.verificationState == VerificationState.REJECTED })
        assertTrue(received.isEmpty())

        collectorJob.cancel()
    }

    @Test
    fun globalEvent_doesNotUpdateWindow_andDoesNotEmitEvent() = messagingTest {
        val window = service.openRoom(roomId, initialPageSize = 100)
        val received = mutableListOf<MessageEvent>()
        val collectorJob = backgroundScope.launch { service.messageEvents.collect { received.add(it) } }
        advanceUntilIdle()

        val globalEvent = DagPayload.GlobalEvent(
            messageId = MessageId(Uuid.random()),
            senderAccountId = remoteAccount,
            prevIds = emptyList(),
            createdAt = clock.now(),
            eventBytes = byteArrayOf(0x01),
            authorDeviceId = FixtureDevicePeerId,
            authorSignature = byteArrayOf(0x01, 0x02, 0x03),
        )
        receive(globalEvent)
        advanceUntilIdle()

        // Window stays empty (GlobalEvent filtered out).
        assertEquals(0, window.displayItems.value.size)
        // No event: control-plane payloads have no display item, so the
        // collector's displayability gate stops them before the emit path.
        assertEquals(0, received.size)

        collectorJob.cancel()
    }

    @Test
    fun roomEvent_doesNotUpdateWindow_andDoesNotEmitEvent() = messagingTest {
        val window = service.openRoom(roomId, initialPageSize = 100)
        val received = mutableListOf<MessageEvent>()
        val collectorJob = backgroundScope.launch { service.messageEvents.collect { received.add(it) } }
        advanceUntilIdle()

        val base = dagEngine.append(roomId, MessageDraft.Text("base"))
        val roomEvent = DagPayload.RoomEvent(
            messageId = MessageId(Uuid.random()),
            roomId = roomId,
            senderAccountId = remoteAccount,
            prevIds = listOf(base.messageId),
            createdAt = clock.now(),
            eventBytes = RoomEventPayload.MemberAdd(remoteAccount).encode(),
            authorDeviceId = FixtureDevicePeerId,
            authorSignature = byteArrayOf(0x01, 0x02, 0x03),
        )
        receive(roomEvent)
        advanceUntilIdle()

        // Window stays empty (RoomEvent filtered out, never mapped to a display item).
        assertEquals(0, window.displayItems.value.size)
        assertEquals(0, received.size)

        collectorJob.cancel()
    }

    @Test
    fun loadOlder_paginatesBackward() = messagingTest {
        // Three messages: m1 (oldest), m2, m3 (newest).
        dagEngine.append(roomId, MessageDraft.Text("a"))
        passTime(1L.seconds)
        dagEngine.append(roomId, MessageDraft.Text("b"))
        passTime(1L.seconds)
        dagEngine.append(roomId, MessageDraft.Text("c"))

        val window = service.openRoom(roomId, initialPageSize = 2)
        advanceUntilIdle()

        // Page size 2: shows m2 and m3 (newest), oldest->newest render.
        assertEquals(2, window.displayItems.value.size)
        assertEquals("b", (window.displayItems.value[0] as MessageDisplayItem.Text).text)
        assertEquals("c", (window.displayItems.value[1] as MessageDisplayItem.Text).text)
        assertTrue(window.hasMoreOlder.value)

        val loaded = window.loadOlder(pageSize = 10)
        advanceUntilIdle()

        assertEquals(1, loaded)
        // Now we have all three: m1 (newly prepended), m2, m3.
        assertEquals(3, window.displayItems.value.size)
        assertEquals("a", (window.displayItems.value[0] as MessageDisplayItem.Text).text)
        assertFalse(window.hasMoreOlder.value)
    }

    @Test
    fun openRoom_withAnchor_loadsHalfAPageEachSideOfIt() = messagingTest {
        val run = seedRun(10)

        val window = service.openRoom(roomId, initialPageSize = 4, anchor = run[4].messageId)
        advanceUntilIdle()

        assertEquals(listOf("m3", "m4", "m5", "m6", "m7"), texts(window))
        assertTrue(window.hasMoreOlder.value)
        assertTrue(window.hasMoreNewer.value)
    }

    @Test
    fun openRoom_withAnchorNearThePresent_hasNothingNewerOnceTheSideRunsShort() = messagingTest {
        val run = seedRun(10)

        val window = service.openRoom(roomId, initialPageSize = 4, anchor = run[8].messageId)
        advanceUntilIdle()

        assertEquals(listOf("m7", "m8", "m9", "m10"), texts(window))
        assertFalse(window.hasMoreNewer.value)
        assertTrue(window.hasMoreOlder.value)
    }

    @Test
    fun openRoom_withUnknownAnchor_opensAtTheLatestMessages() = messagingTest {
        seedRun(6)

        val window = service.openRoom(roomId, initialPageSize = 4, anchor = MessageId(Uuid.random()))
        advanceUntilIdle()

        assertEquals(listOf("m3", "m4", "m5", "m6"), texts(window))
        assertFalse(window.hasMoreNewer.value)
    }

    @Test
    fun openRoom_withAThreadMessageAsAnchor_opensAtTheLatestMessages() = messagingTest {
        val root = seedText(remoteAccount, "root", tick = 1L)
        val reply = seedText(remoteAccount, "reply", tick = 2L, threadRoot = root.messageId)
        seedText(remoteAccount, "after", tick = 3L)

        val window = service.openRoom(roomId, initialPageSize = 2, anchor = reply.messageId)
        advanceUntilIdle()

        assertEquals(listOf("root", "after"), texts(window))
        assertFalse(window.hasMoreNewer.value)
    }

    @Test
    fun jumpTo_anAnchor_reloadsAroundIt_andNullGoesBackToTheLatest() = messagingTest {
        val run = seedRun(10)
        val window = service.openRoom(roomId, initialPageSize = 4)
        advanceUntilIdle()

        assertTrue(window.jumpTo(run[1].messageId, pageSize = 4))
        assertEquals(listOf("m1", "m2", "m3", "m4"), texts(window))
        assertFalse(window.hasMoreOlder.value)
        assertTrue(window.hasMoreNewer.value)

        assertTrue(window.jumpTo(null, pageSize = 4))
        assertEquals(listOf("m7", "m8", "m9", "m10"), texts(window))
        assertTrue(window.hasMoreOlder.value)
        assertFalse(window.hasMoreNewer.value)
    }

    @Test
    fun jumpTo_anInvalidAnchor_returnsFalseAndLeavesTheWindow() = messagingTest {
        seedRun(6)
        val hidden = seedText(remoteAccount, "rejected", tick = 7L, state = VerificationState.REJECTED)
        val stranger = seedText(stranger, "stranger", tick = 8L)
        val window = service.openRoom(roomId, initialPageSize = 4)
        advanceUntilIdle()
        val before = window.displayItems.value

        for (anchor in listOf(MessageId(Uuid.random()), hidden.messageId, stranger.messageId)) {
            assertFalse(window.jumpTo(anchor))
        }

        assertEquals(before, window.displayItems.value)
        assertFalse(window.hasMoreNewer.value)
    }

    @Test
    fun loadNewer_appendsPagesUntilTheWindowIsAtThePresent() = messagingTest {
        val run = seedRun(10)
        val window = service.openRoom(roomId, initialPageSize = 2, anchor = run[1].messageId)
        advanceUntilIdle()
        assertEquals(listOf("m1", "m2", "m3"), texts(window))

        assertEquals(4, window.loadNewer(pageSize = 4))
        assertEquals(listOf("m1", "m2", "m3", "m4", "m5", "m6", "m7"), texts(window))
        assertTrue(window.hasMoreNewer.value)

        assertEquals(3, window.loadNewer(pageSize = 4))
        assertEquals(10, window.displayItems.value.size)
        assertFalse(window.hasMoreNewer.value)
        assertEquals(0, window.loadNewer(pageSize = 4))
    }

    @Test
    fun onNewItem_whileTheWindowHasMoreNewer_isNotInserted_andIsReadAtThePresent() = messagingTest {
        val run = seedRun(6)
        val window = service.openRoom(roomId, initialPageSize = 2, anchor = run[1].messageId)
        advanceUntilIdle()
        assertEquals(listOf("m1", "m2", "m3"), texts(window))

        passTime(1L.seconds)
        service.sendMessage(roomId, Message("live"))
        advanceUntilIdle()

        assertEquals(listOf("m1", "m2", "m3"), texts(window))
        assertEquals(3, window.loadNewer(pageSize = 3))
        assertEquals(1, window.loadNewer(pageSize = 4))
        assertEquals(listOf("m1", "m2", "m3", "m4", "m5", "m6", "live"), texts(window))
        assertFalse(window.hasMoreNewer.value)

        passTime(1L.seconds)
        service.sendMessage(roomId, Message("later"))
        advanceUntilIdle()

        assertEquals("later", texts(window).last())
    }

    @Test
    fun openThread_withAnchor_loadsAroundItWithinTheThread() = messagingTest {
        val root = seedText(remoteAccount, "root", tick = 1L)
        val inThread = seedRun(8, threadRoot = root.messageId)

        val thread = service.openThread(roomId, root.messageId, initialPageSize = 4, anchor = inThread[3].messageId)
        advanceUntilIdle()

        assertEquals(listOf("m2", "m3", "m4", "m5", "m6"), texts(thread))
        assertTrue(thread.hasMoreOlder.value)
        assertTrue(thread.hasMoreNewer.value)
        assertFalse(thread.jumpTo(root.messageId))
        assertEquals(2, thread.loadNewer(pageSize = 10))
        assertEquals("m8", texts(thread).last())
    }

    @Test
    fun openRoom_leavesThreadMessagesOut_andTheRootCarriesItsSummary() = messagingTest {
        val root = dagEngine.append(roomId, MessageDraft.Text("root"))
        passTime(1L.seconds)
        dagEngine.append(roomId, MessageDraft.Text("in thread", threadRoot = root.messageId, threadName = "Plans"))

        val window = service.openRoom(roomId)
        advanceUntilIdle()

        val items = window.displayItems.value
        assertEquals(1, items.size)
        val shown = items.single() as MessageDisplayItem.Text
        assertEquals("root", shown.text)
        assertEquals(1, shown.thread?.replyCount)
        assertEquals("Plans", shown.thread?.name)
        window.close()
    }
}
