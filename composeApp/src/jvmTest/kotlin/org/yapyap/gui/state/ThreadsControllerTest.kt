package org.yapyap.gui.state

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.runtime.message.IncomingMessageEvent
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.orchestrator.runtime.message.SendMessageResult
import org.yapyap.orchestrator.runtime.message.SendRefusal
import org.yapyap.orchestrator.runtime.message.ThreadSummary
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlin.uuid.Uuid

@OptIn(ExperimentalCoroutinesApi::class)
class ThreadsControllerTest {
    private val room = RoomId(Uuid.random())
    private val me = AccountId("me")
    private val root = MessageId(Uuid.random())
    private val at = Instant.fromEpochMilliseconds(0)
    private val errors = mutableListOf<String>()

    private fun text(id: MessageId = MessageId(Uuid.random())) = MessageDisplayItem.Text(id, me, at, "hi", emptyList())

    private fun summary(rootId: MessageId = root, replies: Int = 1) = ThreadSummary(rootId, "name", replies, at)

    private fun TestScope.started(messaging: FakeMessagingService) =
        ThreadsController(backgroundScope, messaging, room) { errors += it }.also {
            it.start()
            runCurrent()
        }

    @Test
    fun start_readsTheRoomsThreadsWithTheirRootMessages() = runTest {
        val messaging = FakeMessagingService()
        messaging.threadList = listOf(summary())
        messaging.messages[root] = text(root)

        val controller = started(messaging)

        val entry = controller.state.value.threads.single()
        assertEquals(root, entry.summary.rootId)
        assertEquals(root, entry.root?.messageId)
    }

    @Test
    fun incomingEvent_inThisRoom_refreshesTheList() = runTest {
        val messaging = FakeMessagingService()
        val controller = started(messaging)
        assertTrue(controller.state.value.threads.isEmpty())

        messaging.threadList = listOf(summary())
        messaging.incoming.emit(IncomingMessageEvent(room, me, text()))
        runCurrent()

        assertEquals(1, controller.state.value.threads.size)
    }

    @Test
    fun incomingEvent_inAnotherRoom_leavesTheListAlone() = runTest {
        val messaging = FakeMessagingService()
        val controller = started(messaging)

        messaging.threadList = listOf(summary())
        messaging.incoming.emit(IncomingMessageEvent(RoomId(Uuid.random()), me, text()))
        runCurrent()

        assertTrue(controller.state.value.threads.isEmpty())
    }

    @Test
    fun openThread_servesTheWindowItemsAndCloseThreadClosesIt() = runTest {
        val messaging = FakeMessagingService()
        messaging.messages[root] = text(root)
        val controller = started(messaging)

        controller.openThread(root, null)
        runCurrent()
        val reply = text()
        messaging.threadWindow.items.value = listOf(reply)
        runCurrent()

        assertEquals(listOf(root), messaging.openedThreads)
        assertEquals(root, controller.state.value.open?.root?.messageId)
        assertEquals(listOf<MessageDisplayItem>(reply), controller.state.value.open?.items)
        assertEquals(0, messaging.threadWindow.closed)

        controller.closeThread()
        runCurrent()

        assertEquals(1, messaging.threadWindow.closed)
        assertNull(controller.state.value.open)
    }

    @Test
    fun openThread_whileAnotherIsOpen_closesTheFirstWindow() = runTest {
        val messaging = FakeMessagingService()
        val controller = started(messaging)
        controller.openThread(root, null)
        runCurrent()

        val other = MessageId(Uuid.random())
        controller.openThread(other, null)
        runCurrent()

        assertEquals(1, messaging.threadWindow.closed)
        assertEquals(listOf(root, other), messaging.openedThreads)
        assertEquals(other, controller.state.value.open?.rootId)
    }

    @Test
    fun dispose_closesTheOpenWindow() = runTest {
        val messaging = FakeMessagingService()
        val controller = started(messaging)
        controller.openThread(root, null)
        runCurrent()

        controller.dispose()
        runCurrent()

        assertEquals(1, messaging.threadWindow.closed)
    }

    @Test
    fun send_firstMessageOfNewThread_carriesTheNameAndLaterOnesDoNot() = runTest {
        val messaging = FakeMessagingService()
        messaging.sendResult = { error("unused") }
        val controller = started(messaging)
        messaging.sendResult = { SendMessageResult.Preparing(Uuid.random()) }
        controller.openThread(root, "Plans")
        runCurrent()
        assertTrue(controller.state.value.open!!.naming)
        controller.setName("  Trip plans ")

        controller.send("first", 1000)
        runCurrent()
        controller.send("second", 1000)
        runCurrent()

        assertEquals(listOf("Trip plans", null), messaging.sent.map { it.threadName })
        assertEquals(listOf(root, root), messaging.sent.map { it.threadRoot })
        assertFalse(controller.state.value.open!!.naming)
    }

    @Test
    fun send_blankName_sendsNoName() = runTest {
        val messaging = FakeMessagingService()
        val controller = started(messaging)
        messaging.sendResult = { SendMessageResult.Preparing(Uuid.random()) }
        controller.openThread(root, "x")
        runCurrent()
        controller.setName("   ")

        controller.send("first", 1000)
        runCurrent()

        assertNull(messaging.sent.single().threadName)
    }

    @Test
    fun send_refused_keepsTheNameAndTextWithTheCaller() = runTest {
        val messaging = FakeMessagingService()
        val controller = started(messaging)
        messaging.sendResult = { SendMessageResult.Refused(SendRefusal.NotMember) }
        controller.openThread(root, "Plans")
        runCurrent()
        var accepted = false

        controller.send("first", 1000) { accepted = true }
        runCurrent()

        assertFalse(accepted)
        assertEquals(1, errors.size)
        assertTrue(controller.state.value.open!!.naming)
    }

    @Test
    fun setName_overTheLimit_isCapped() = runTest {
        val messaging = FakeMessagingService()
        val controller = started(messaging)
        controller.openThread(root, "x")
        runCurrent()

        controller.setName("a".repeat(messaging.maxThreadNameChars + 10))

        assertEquals(messaging.maxThreadNameChars, controller.state.value.open?.name?.length)
    }

    @Test
    fun openThread_existingThread_showsNoNameField() = runTest {
        val messaging = FakeMessagingService()
        val controller = started(messaging)

        controller.openThread(root, null)
        runCurrent()

        assertFalse(controller.state.value.open!!.naming)
    }

    @Test
    fun jumpTo_beforeTheWindowIsOpen_waitsForIt() = runTest {
        val messaging = FakeMessagingService()
        val controller = started(messaging)
        val target = MessageId(Uuid.random())

        controller.openThread(root, null)
        controller.jumpTo(target)
        runCurrent()

        assertEquals(listOf<MessageId?>(target), messaging.threadWindow.jumps)
        assertEquals(target, controller.state.value.open?.scrollTarget)
        assertEquals(target, controller.state.value.open?.highlighted)
    }

    @Test
    fun openThread_withAnchor_opensAroundItAndTargetsIt() = runTest {
        val messaging = FakeMessagingService()
        val controller = started(messaging)
        val anchor = MessageId(Uuid.random())

        controller.openThread(root, null, anchor)
        runCurrent()

        assertEquals(listOf<MessageId?>(anchor), messaging.threadAnchors)
        assertEquals(anchor, controller.state.value.open?.scrollTarget)
        assertEquals(anchor, controller.state.value.open?.highlighted)
    }

    @Test
    fun openThread_withoutAnchor_targetsNothing() = runTest {
        val messaging = FakeMessagingService()
        val controller = started(messaging)

        controller.openThread(root, null)
        runCurrent()

        assertEquals(listOf<MessageId?>(null), messaging.threadAnchors)
        assertNull(controller.state.value.open?.scrollTarget)
    }

    @Test
    fun jumpTo_loadedReply_onlyScrollsToIt() = runTest {
        val messaging = FakeMessagingService()
        val controller = started(messaging)
        controller.openThread(root, null)
        runCurrent()
        val reply = text()
        messaging.threadWindow.items.value = listOf(reply)
        runCurrent()

        controller.jumpTo(reply.messageId)
        runCurrent()

        assertEquals(emptyList(), messaging.threadWindow.jumps)
        assertEquals(reply.messageId, controller.state.value.open?.scrollTarget)
    }

    @Test
    fun jumpTo_replyNotLoaded_reloadsTheThreadAroundIt() = runTest {
        val messaging = FakeMessagingService()
        val controller = started(messaging)
        controller.openThread(root, null)
        runCurrent()
        val older = MessageId(Uuid.random())

        controller.jumpTo(older)
        runCurrent()

        assertEquals(listOf<MessageId?>(older), messaging.threadWindow.jumps)
        assertEquals(older, controller.state.value.open?.scrollTarget)
    }

    @Test
    fun jumpTo_messageTheThreadCannotShow_reportsIt() = runTest {
        val messaging = FakeMessagingService()
        messaging.threadWindow.jumpResult = false
        val controller = started(messaging)
        controller.openThread(root, null)
        runCurrent()

        controller.jumpTo(MessageId(Uuid.random()))
        runCurrent()

        assertEquals(1, errors.size)
        assertNull(controller.state.value.open?.scrollTarget)
    }

    @Test
    fun send_withAReplyTarget_passesItToTheService() = runTest {
        val messaging = FakeMessagingService()
        val controller = started(messaging)
        messaging.sendResult = { SendMessageResult.Preparing(Uuid.random()) }
        controller.openThread(root, null)
        runCurrent()
        val quoted = MessageId(Uuid.random())

        controller.send("hi", 1000, quoted)
        runCurrent()

        assertEquals(quoted, messaging.sent.single().replyTo)
        assertEquals(root, messaging.sent.single().threadRoot)
    }
}
