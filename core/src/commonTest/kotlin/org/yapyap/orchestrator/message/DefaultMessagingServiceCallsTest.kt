package org.yapyap.orchestrator.message

import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import org.yapyap.orchestrator.dag.MessageDraft
import org.yapyap.orchestrator.runtime.message.IncomingMessageEvent
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.persistence.FixtureDevicePeerId
import org.yapyap.protocol.envelopes.CallChange
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.encodeNode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Call log lines and nodes this build cannot read (docs/modules/av/design.md §6.2). */
class DefaultMessagingServiceCallsTest {
    @Test
    fun openRoom_withCallNodes_showsCallLinesInOrderWithMessages() = messagingTest {
        val text = seedText(remoteAccount, "hello", tick = 5L)
        val joined = seedCall(CallChange.JOINED, tick = 10L, prev = listOf(text.messageId))
        seedCall(CallChange.LEFT, tick = 25L, prev = listOf(joined.messageId))

        val window = service.openRoom(roomId, initialPageSize = 100)
        advanceUntilIdle()

        val items = window.displayItems.value
        assertEquals(3, items.size)
        assertIs<MessageDisplayItem.Text>(items[0])
        val opener = assertIs<MessageDisplayItem.Call>(items[1])
        assertEquals(remoteAccount, opener.accountId)
        assertEquals(FixtureDevicePeerId, opener.device)
        assertEquals(CallChange.JOINED, opener.change)
        assertTrue(opener.boundary)
        val closing = assertIs<MessageDisplayItem.Call>(items[2])
        assertEquals(CallChange.LEFT, closing.change)
        assertTrue(closing.boundary)
        assertEquals(listOf(opener, closing), window.calls.value)
        window.close()
    }

    @Test
    fun openRoom_opaqueNodeThatIsNotText_mapsToNoDisplayItem() = messagingTest {
        val opaqueCall = DagPayload.decode(
            call(CallChange.JOINED, tick = 10L).encodeNode(
                bodyVersion = 2,
                body = byteArrayOf(0, 0)
            ),
        )
        assertIs<DagPayload.Opaque>(opaqueCall)
        world.store(opaqueCall)

        val window = service.openRoom(roomId, initialPageSize = 100)
        advanceUntilIdle()

        assertTrue(window.displayItems.value.isEmpty())
        assertTrue(window.calls.value.isEmpty())
        window.close()
    }

    @Test
    fun openRoom_opaqueText_mapsToAnUnreadableItem() = messagingTest {
        val text = incomingText("unused", emptyList(), tick = 10L)
        val opaqueText = DagPayload.decode(text.encodeNode(bodyVersion = 2, body = byteArrayOf(9)))
        assertIs<DagPayload.Opaque>(opaqueText)
        world.store(opaqueText)

        val window = service.openRoom(roomId, initialPageSize = 100)
        advanceUntilIdle()

        val item = assertIs<MessageDisplayItem.Unreadable>(window.displayItems.value.single())
        assertEquals(text.messageId, item.messageId)
        window.close()
    }

    @Test
    fun incomingCallNode_appearsInDisplayItemsAndInCalls() = messagingTest {
        val joined = seedCall(CallChange.JOINED, tick = 10L)
        val window = service.openRoom(roomId, initialPageSize = 100)
        advanceUntilIdle()
        assertEquals(1, window.calls.value.size)

        receive(call(CallChange.LEFT, tick = 25L, prev = listOf(joined.messageId)))
        advanceUntilIdle()

        val lines = callLines(window)
        assertEquals(2, lines.size)
        assertEquals(CallChange.LEFT, lines[1].change)
        assertEquals(lines, window.calls.value)
        window.close()
    }

    @Test
    fun localCallNode_appearsInTheWindow() = messagingTest {
        val window = service.openRoom(roomId, initialPageSize = 100)
        advanceUntilIdle()
        assertTrue(window.displayItems.value.isEmpty())

        val node = dagEngine.append(roomId, MessageDraft.Call(CallChange.JOINED, boundary = true)) as DagPayload.Call
        localCallNodes.emit(node)
        advanceUntilIdle()

        val line = assertIs<MessageDisplayItem.Call>(window.displayItems.value.single())
        assertEquals(node.messageId, line.messageId)
        assertEquals(localAccount, line.accountId)
        assertEquals(CallChange.JOINED, line.change)
        assertTrue(line.boundary)
        assertEquals(listOf(line), window.calls.value)
        window.close()
    }

    @Test
    fun callNodes_neverRaiseIncomingEvents_orBecomePreviews() = messagingTest {
        val text = seedText(remoteAccount, "latest text", tick = 5L)
        val received = mutableListOf<IncomingMessageEvent>()
        val collectorJob = backgroundScope.launch { service.incomingMessageEvents.collect { received.add(it) } }
        advanceUntilIdle()

        receive(call(CallChange.JOINED, tick = 10L, prev = listOf(text.messageId)))
        advanceUntilIdle()

        assertTrue(received.isEmpty())
        val preview = service.roomPreview(roomId)
        assertNotNull(preview)
        assertEquals("latest text", assertIs<MessageDisplayItem.Text>(preview.item).text)
        collectorJob.cancel()
    }

    @Test
    fun roomPreview_callOnlyRoom_isNull() = messagingTest {
        val joined = seedCall(CallChange.JOINED, tick = 10L)
        val received = mutableListOf<IncomingMessageEvent>()
        val collectorJob = backgroundScope.launch { service.incomingMessageEvents.collect { received.add(it) } }
        advanceUntilIdle()

        receive(call(CallChange.LEFT, tick = 25L, prev = listOf(joined.messageId)))
        advanceUntilIdle()

        assertTrue(received.isEmpty())
        assertNull(service.roomPreview(roomId))
        collectorJob.cancel()
    }

    @Test
    fun threadWindow_neverShowsCallLines() = messagingTest {
        val root = seedText(remoteAccount, "root", tick = 1L)
        seedText(remoteAccount, "reply", tick = 2L, threadRoot = root.messageId)
        val joined = seedCall(CallChange.JOINED, tick = 3L, prev = listOf(root.messageId))
        seedCall(CallChange.LEFT, tick = 4L, prev = listOf(joined.messageId))

        val main = service.openRoom(roomId, initialPageSize = 100)
        val thread = service.openThread(roomId, root.messageId, initialPageSize = 100)
        advanceUntilIdle()

        // The main chat does carry the call, so the thread's empty call list is not vacuous.
        assertEquals(2, main.calls.value.size)
        assertTrue(thread.calls.value.isEmpty())
        assertTrue(thread.displayItems.value.none { it is MessageDisplayItem.Call })
        assertEquals(listOf("reply"), thread.displayItems.value.map { assertIs<MessageDisplayItem.Text>(it).text })
        main.close()
        thread.close()
    }
}
