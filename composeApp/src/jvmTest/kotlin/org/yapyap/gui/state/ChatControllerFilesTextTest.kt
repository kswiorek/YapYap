@file:OptIn(ExperimentalCoroutinesApi::class)

package org.yapyap.gui.state

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.uuid.Uuid
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.gui.state.RoomFixtures.me
import org.yapyap.orchestrator.runtime.message.OutgoingSendState
import org.yapyap.orchestrator.runtime.message.SendMessageResult
import org.yapyap.orchestrator.runtime.message.SendRefusal
import org.yapyap.protocol.MessageId

class ChatControllerFilesTextTest {

    private fun TestScope.fixture() = ChatFixture(this)

    @Test
    fun send_refusedWithFiles_keepsTrayAndShowsError() = runTest {
        val f = fixture()
        f.messaging.sendResult = { SendMessageResult.Refused(SendRefusal.HistoryIncomplete) }
        val controller = f.started()
        controller.attach(listOf(f.file), keepCopyMaxBytes = 1000)

        controller.send("hello", maxBytes = 1000)
        awaitSignal { controller.state.first { it.sendError != null } }

        assertEquals(1, controller.state.value.tray.size)
    }

    @Test
    fun outgoingSends_sentAndMessageInWindow_isAcknowledgedOnceWithRefusedFilesToasted() = runTest {
        val f = fixture()
        val controller = f.started()
        val id = MessageId(Uuid.random())
        f.messaging.report(f.report(OutgoingSendState.Sent(id), SendRefusal.FileUnreadable))
        runCurrent()

        f.messaging.window.items.value = listOf(f.landed(id))
        runCurrent()

        assertEquals(listOf(f.sendId), f.messaging.acknowledged)
        f.errors.next()
        assertEquals(1, f.errors.all.size)
        assertTrue(controller.state.value.sends.isEmpty())
    }

    @Test
    fun send_overTheLimit_isNotAcceptedAndKeepsTheTextForTheCaller() = runTest {
        val f = fixture()
        val controller = f.started()
        var accepted = 0

        controller.send("x".repeat(11), maxBytes = 10) { accepted++ }
        awaitSignal { controller.state.first { it.sendError != null } }

        assertEquals(0, accepted)
        assertTrue(f.messaging.sent.isEmpty())
    }

    @Test
    fun send_refusedWithFiles_isNotAccepted() = runTest {
        val f = fixture()
        f.messaging.sendResult = { SendMessageResult.Refused(SendRefusal.NotMember) }
        val controller = f.started()
        controller.attach(listOf(f.file), keepCopyMaxBytes = 1000)
        var accepted = 0

        controller.send("hello", maxBytes = 1000) { accepted++ }
        awaitSignal { controller.state.first { it.sendError != null } }

        assertEquals(0, accepted)
    }

    @Test
    fun displayItems_localIdKnownOnlyLater_stillReplacesThePendingRow() = runTest {
        val f = fixture()
        f.messaging.sendResult = { error("offline") }
        f.localId = null
        val controller = f.started()
        controller.send("hello", maxBytes = 1000)
        runCurrent()
        awaitSignal { controller.state.first { it.pending.singleOrNull()?.state is PendingState.Failed } }

        f.localId = me
        f.messaging.window.items.value = listOf(f.landed(MessageId(Uuid.random())))
        runCurrent()

        assertTrue(controller.state.value.pending.isEmpty())
    }
}
