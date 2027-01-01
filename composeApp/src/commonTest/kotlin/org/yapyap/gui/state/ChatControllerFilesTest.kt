package org.yapyap.gui.state

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.uuid.Uuid
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.runtime.message.OutgoingSendState
import org.yapyap.orchestrator.runtime.message.SendMessageResult
import org.yapyap.orchestrator.runtime.message.SendRefusal
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId

class ChatControllerFilesTest {

    private fun TestScope.fixture() = ChatFixture(this)

    @Test
    fun send_withFiles_clearsTrayOnPreparingAndAddsNoOptimisticRow() = runTest {
        val f = fixture()
        f.messaging.sendResult = { SendMessageResult.Preparing(f.sendId) }
        val controller = f.started()
        controller.attach(listOf(f.file), keepCopyMaxBytes = 1000)

        controller.send("hello", maxBytes = 1000)
        runCurrent()

        assertTrue(controller.state.value.tray.isEmpty())
        assertTrue(controller.state.value.pending.isEmpty())
        assertEquals(listOf("a.txt"), f.messaging.sent.single().pickedFiles.map { it.fileName })
    }

    @Test
    fun attach_keepCopyDefault_followsTheSizeLimit() = runTest {
        val f = fixture()
        val controller = f.started()

        controller.attach(listOf(f.file, f.file.copy(sizeBytes = 5000)), keepCopyMaxBytes = 1000)

        assertEquals(listOf(true, false), controller.state.value.tray.map { it.keepCopy })
    }

    @Test
    fun attach_copyOnlyFileAboveTheLimit_keepsACopy() = runTest {
        val f = fixture()
        val controller = f.started()

        controller.attach(listOf(f.file.copy(sizeBytes = 5000, copyOnly = true)), keepCopyMaxBytes = 1000)

        assertEquals(listOf(true), controller.state.value.tray.map { it.keepCopy })
    }

    @Test
    fun tray_filesOfTheLeftChat_waitInTheNextController() = runTest {
        val f = fixture()
        val left = f.started()
        left.attach(listOf(f.file), keepCopyMaxBytes = 1000)
        val waiting = left.state.value.tray

        assertEquals(waiting, f.controller(tray = waiting).state.value.tray)
    }

    @Test
    fun outgoingSends_sentBeforeMessageLands_isNotAcknowledged() = runTest {
        val f = fixture()
        f.started()
        val id = MessageId(Uuid.random())

        f.messaging.report(f.report(OutgoingSendState.Sent(id)))
        runCurrent()

        assertTrue(f.messaging.acknowledged.isEmpty())
    }

    @Test
    fun outgoingSends_otherRoom_isIgnored() = runTest {
        val f = fixture()
        val controller = f.started()

        f.messaging.report(f.report(OutgoingSendState.Preparing).copy(roomId = RoomId(Uuid.random())))
        runCurrent()

        assertTrue(controller.state.value.sends.isEmpty())
    }

    @Test
    fun retrySend_afterFailure_resendsTheSameFilesAndDismissesTheReport() = runTest {
        val f = fixture()
        f.messaging.sendResult = { SendMessageResult.Preparing(f.sendId) }
        val controller = f.started()
        controller.attach(listOf(f.file), keepCopyMaxBytes = 1000)
        controller.send("hello", maxBytes = 1000)
        runCurrent()
        f.messaging.report(f.report(OutgoingSendState.Failed(SendRefusal.SendFailed)))
        runCurrent()

        controller.retrySend(f.sendId)
        runCurrent()

        assertEquals(2, f.messaging.sent.size)
        assertEquals(f.messaging.sent[0], f.messaging.sent[1])
        assertEquals(listOf(f.sendId), f.messaging.acknowledged)
    }

    @Test
    fun dismissSend_whilePreparing_acknowledgesTheSend() = runTest {
        val f = fixture()
        val controller = f.started()
        f.messaging.report(f.report(OutgoingSendState.Preparing))
        runCurrent()

        controller.dismissSend(f.sendId)
        runCurrent()

        assertEquals(listOf(f.sendId), f.messaging.acknowledged)
    }

    @Test
    fun send_textOnly_isAcceptedAtOnceAndShowsAPendingRow() = runTest {
        val f = fixture()
        f.messaging.sendResult = { SendMessageResult.Preparing(f.sendId) }
        val controller = f.started()
        var accepted = 0

        controller.send("hello", maxBytes = 1000) { accepted++ }

        assertEquals(1, accepted)
        assertEquals(listOf("hello"), controller.state.value.pending.map { it.text })
    }

    @Test
    fun send_withFilesPreparing_isAcceptedOnlyOnceTheServiceTookIt() = runTest {
        val f = fixture()
        f.messaging.sendResult = { SendMessageResult.Preparing(f.sendId) }
        val controller = f.started()
        controller.attach(listOf(f.file), keepCopyMaxBytes = 1000)
        var accepted = 0

        controller.send("hello", maxBytes = 1000) { accepted++ }
        assertEquals(0, accepted)
        runCurrent()

        assertEquals(1, accepted)
    }
}
