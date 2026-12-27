@file:OptIn(ExperimentalCoroutinesApi::class)

package org.yapyap.gui.state

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.gui.state.RoomFixtures.me
import org.yapyap.gui.state.RoomFixtures.text
import org.yapyap.orchestrator.runtime.message.IncomingMessageEvent
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.orchestrator.runtime.message.SendMessageResult
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId

class ThreadsControllerTest {

    private fun TestScope.fixture() = ThreadsFixture(this)

    @Test
    fun start_readsTheRoomsThreadsWithTheirRootMessages() = runTest {
        val f = fixture()
        f.messaging.threadList = listOf(f.summary())
        f.messaging.messages[f.root] = text(from = me, id = f.root)

        val controller = f.started()

        val entry = controller.state.value.threads.single()
        assertEquals(f.root, entry.summary.rootId)
        assertEquals(f.root, entry.root?.messageId)
    }

    @Test
    fun incomingEvent_inThisRoom_refreshesTheList() = runTest {
        val f = fixture()
        val controller = f.started()
        assertTrue(controller.state.value.threads.isEmpty())

        f.messaging.threadList = listOf(f.summary())
        f.messaging.incoming.emit(IncomingMessageEvent(f.room, me, text(from = me)))
        runCurrent()

        assertEquals(1, controller.state.value.threads.size)
    }

    @Test
    fun incomingEvent_inAnotherRoom_leavesTheListAlone() = runTest {
        val f = fixture()
        val controller = f.started()

        f.messaging.threadList = listOf(f.summary())
        f.messaging.incoming.emit(IncomingMessageEvent(RoomId(Uuid.random()), me, text(from = me)))
        runCurrent()

        assertTrue(controller.state.value.threads.isEmpty())
    }

    @Test
    fun openThread_servesTheWindowItemsAndCloseThreadClosesIt() = runTest {
        val f = fixture()
        f.messaging.messages[f.root] = text(from = me, id = f.root)
        val controller = f.started()

        controller.openThread(f.root, null)
        runCurrent()
        val reply = text(from = me)
        f.messaging.threadWindow.items.value = listOf(reply)
        runCurrent()

        assertEquals(listOf(f.root), f.messaging.openedThreads)
        assertEquals(f.root, controller.state.value.open?.root?.messageId)
        assertEquals(listOf<MessageDisplayItem>(reply), controller.state.value.open?.items)
        assertEquals(0, f.messaging.threadWindow.closed)

        controller.closeThread()
        runCurrent()

        assertEquals(1, f.messaging.threadWindow.closed)
        assertNull(controller.state.value.open)
    }

    @Test
    fun openThread_whileAnotherIsOpen_closesTheFirstWindow() = runTest {
        val f = fixture()
        val controller = f.started()
        controller.openThread(f.root, null)
        runCurrent()

        val other = MessageId(Uuid.random())
        controller.openThread(other, null)
        runCurrent()

        assertEquals(1, f.messaging.threadWindow.closed)
        assertEquals(listOf(f.root, other), f.messaging.openedThreads)
        assertEquals(other, controller.state.value.open?.rootId)
    }

    @Test
    fun dispose_closesTheOpenWindow() = runTest {
        val f = fixture()
        val controller = f.started()
        controller.openThread(f.root, null)
        runCurrent()

        controller.dispose()
        runCurrent()

        assertEquals(1, f.messaging.threadWindow.closed)
    }

    @Test
    fun send_firstMessageOfNewThread_carriesTheNameAndLaterOnesDoNot() = runTest {
        val f = fixture()
        f.messaging.sendResult = { error("unused") }
        val controller = f.started()
        f.messaging.sendResult = { SendMessageResult.Preparing(Uuid.random()) }
        controller.openThread(f.root, "Plans")
        runCurrent()
        assertTrue(controller.state.value.open!!.naming)
        controller.setName("  Trip plans ")

        controller.send("first", 1000)
        runCurrent()
        controller.send("second", 1000)
        runCurrent()

        assertEquals(listOf("Trip plans", null), f.messaging.sent.map { it.threadName })
        assertEquals(listOf(f.root, f.root), f.messaging.sent.map { it.threadRoot })
        assertFalse(controller.state.value.open!!.naming)
    }

    @Test
    fun send_blankName_sendsNoName() = runTest {
        val f = fixture()
        val controller = f.started()
        f.messaging.sendResult = { SendMessageResult.Preparing(Uuid.random()) }
        controller.openThread(f.root, "x")
        runCurrent()
        controller.setName("   ")

        controller.send("first", 1000)
        runCurrent()

        assertNull(f.messaging.sent.single().threadName)
    }

    @Test
    fun setName_overTheLimit_isCapped() = runTest {
        val f = fixture()
        val controller = f.started()
        controller.openThread(f.root, "x")
        runCurrent()

        controller.setName("a".repeat(f.messaging.maxThreadNameChars + 10))

        assertEquals(f.messaging.maxThreadNameChars, controller.state.value.open?.name?.length)
    }

    @Test
    fun openThread_existingThread_showsNoNameField() = runTest {
        val f = fixture()
        val controller = f.started()

        controller.openThread(f.root, null)
        runCurrent()

        assertFalse(controller.state.value.open!!.naming)
    }

    @Test
    fun jumpTo_beforeTheWindowIsOpen_waitsForIt() = runTest {
        val f = fixture()
        val controller = f.started()
        val target = MessageId(Uuid.random())

        controller.openThread(f.root, null)
        controller.jumpTo(target)
        runCurrent()

        assertEquals(listOf<MessageId?>(target), f.messaging.threadWindow.jumps)
        assertEquals(target, controller.state.value.open?.scrollTarget)
        assertEquals(target, controller.state.value.open?.highlighted)
    }

    @Test
    fun openThread_withAnchor_opensAroundItAndTargetsIt() = runTest {
        val f = fixture()
        val controller = f.started()
        val anchor = MessageId(Uuid.random())

        controller.openThread(f.root, null, anchor)
        runCurrent()

        assertEquals(listOf<MessageId?>(anchor), f.messaging.threadAnchors)
        assertEquals(anchor, controller.state.value.open?.scrollTarget)
        assertEquals(anchor, controller.state.value.open?.highlighted)
    }

    @Test
    fun openThread_withoutAnchor_targetsNothing() = runTest {
        val f = fixture()
        val controller = f.started()

        controller.openThread(f.root, null)
        runCurrent()

        assertEquals(listOf<MessageId?>(null), f.messaging.threadAnchors)
        assertNull(controller.state.value.open?.scrollTarget)
    }

    @Test
    fun jumpTo_loadedReply_onlyScrollsToIt() = runTest {
        val f = fixture()
        val controller = f.started()
        controller.openThread(f.root, null)
        runCurrent()
        val reply = text(from = me)
        f.messaging.threadWindow.items.value = listOf(reply)
        runCurrent()

        controller.jumpTo(reply.messageId)
        runCurrent()

        assertEquals(emptyList(), f.messaging.threadWindow.jumps)
        assertEquals(reply.messageId, controller.state.value.open?.scrollTarget)
    }

    @Test
    fun jumpTo_replyNotLoaded_reloadsTheThreadAroundIt() = runTest {
        val f = fixture()
        val controller = f.started()
        controller.openThread(f.root, null)
        runCurrent()
        val older = MessageId(Uuid.random())

        controller.jumpTo(older)
        runCurrent()

        assertEquals(listOf<MessageId?>(older), f.messaging.threadWindow.jumps)
        assertEquals(older, controller.state.value.open?.scrollTarget)
    }

    @Test
    fun send_withAReplyTarget_passesItToTheService() = runTest {
        val f = fixture()
        val controller = f.started()
        f.messaging.sendResult = { SendMessageResult.Preparing(Uuid.random()) }
        controller.openThread(f.root, null)
        runCurrent()
        val quoted = MessageId(Uuid.random())

        controller.send("hi", 1000, quoted)
        runCurrent()

        assertEquals(quoted, f.messaging.sent.single().replyTo)
        assertEquals(f.root, f.messaging.sent.single().threadRoot)
    }
}
