package org.yapyap.gui.state

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.io.files.Path
import org.yapyap.gui.platform.LocalFile
import org.yapyap.orchestrator.file.FileSource
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.orchestrator.runtime.message.OutgoingFile
import org.yapyap.orchestrator.runtime.message.OutgoingSend
import org.yapyap.orchestrator.runtime.message.OutgoingSendState
import org.yapyap.orchestrator.runtime.message.SendMessageResult
import org.yapyap.orchestrator.runtime.message.SendRefusal
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlin.uuid.Uuid

@OptIn(ExperimentalCoroutinesApi::class)
class ChatControllerFilesTest {
    private val room = RoomId(Uuid.random())
    private val me = AccountId("me")
    private val sendId = Uuid.random()
    private val file = LocalFile("a.txt", "text/plain", 100, FileSource.LocalPath(Path("/tmp/a.txt")))
    private val toasts = mutableListOf<String>()
    private var localId: AccountId? = me

    private fun TestScope.started(messaging: FakeMessagingService) =
        ChatController(backgroundScope, messaging, room, { localId }, { null }) { toasts += it }.also {
            it.start()
            runCurrent()
        }

    private fun report(state: OutgoingSendState, refusal: SendRefusal? = null) = OutgoingSend(
        sendId, room, "hello", listOf(OutgoingFile("a.txt", 10, 100, refusal)), state,
    )

    private fun landed(id: MessageId) =
        MessageDisplayItem.Text(id, me, Instant.fromEpochMilliseconds(0), "hello", emptyList())

    @Test
    fun send_withFiles_clearsTrayOnPreparingAndAddsNoOptimisticRow() = runTest {
        val messaging = FakeMessagingService()
        messaging.sendResult = { SendMessageResult.Preparing(sendId) }
        val controller = started(messaging)
        controller.attach(listOf(file), keepCopyMaxBytes = 1000)

        controller.send("hello", maxBytes = 1000)
        runCurrent()

        assertTrue(controller.state.value.tray.isEmpty())
        assertTrue(controller.state.value.pending.isEmpty())
        assertEquals(listOf("a.txt"), messaging.sent.single().pickedFiles.map { it.fileName })
    }

    @Test
    fun attach_keepCopyDefault_followsTheSizeLimit() = runTest {
        val controller = started(FakeMessagingService())

        controller.attach(listOf(file, file.copy(sizeBytes = 5000)), keepCopyMaxBytes = 1000)

        assertEquals(listOf(true, false), controller.state.value.tray.map { it.keepCopy })
    }

    @Test
    fun attach_copyOnlyFileAboveTheLimit_keepsACopy() = runTest {
        val controller = started(FakeMessagingService())

        controller.attach(listOf(file.copy(sizeBytes = 5000, copyOnly = true)), keepCopyMaxBytes = 1000)

        assertEquals(listOf(true), controller.state.value.tray.map { it.keepCopy })
    }

    @Test
    fun send_refusedWithFiles_keepsTrayAndShowsError() = runTest {
        val messaging = FakeMessagingService()
        messaging.sendResult = { SendMessageResult.Refused(SendRefusal.HistoryIncomplete) }
        val controller = started(messaging)
        controller.attach(listOf(file), keepCopyMaxBytes = 1000)

        controller.send("hello", maxBytes = 1000)
        runCurrent()

        assertEquals(1, controller.state.value.tray.size)
        assertTrue(controller.state.value.sendError != null)
    }

    @Test
    fun outgoingSends_sentBeforeMessageLands_isNotAcknowledged() = runTest {
        val messaging = FakeMessagingService()
        started(messaging)
        val id = MessageId(Uuid.random())

        messaging.report(report(OutgoingSendState.Sent(id)))
        runCurrent()

        assertTrue(messaging.acknowledged.isEmpty())
    }

    @Test
    fun outgoingSends_sentAndMessageInWindow_isAcknowledgedOnceWithRefusedFilesToasted() = runTest {
        val messaging = FakeMessagingService()
        val controller = started(messaging)
        val id = MessageId(Uuid.random())
        messaging.report(report(OutgoingSendState.Sent(id), SendRefusal.FileUnreadable))
        runCurrent()

        messaging.window.items.value = listOf(landed(id))
        runCurrent()

        assertEquals(listOf(sendId), messaging.acknowledged)
        assertEquals(1, toasts.size)
        assertTrue(controller.state.value.sends.isEmpty())
    }

    @Test
    fun outgoingSends_otherRoom_isIgnored() = runTest {
        val messaging = FakeMessagingService()
        val controller = started(messaging)

        messaging.report(report(OutgoingSendState.Preparing).copy(roomId = RoomId(Uuid.random())))
        runCurrent()

        assertTrue(controller.state.value.sends.isEmpty())
    }

    @Test
    fun retrySend_afterFailure_resendsTheSameFilesAndDismissesTheReport() = runTest {
        val messaging = FakeMessagingService()
        messaging.sendResult = { SendMessageResult.Preparing(sendId) }
        val controller = started(messaging)
        controller.attach(listOf(file), keepCopyMaxBytes = 1000)
        controller.send("hello", maxBytes = 1000)
        runCurrent()
        messaging.report(report(OutgoingSendState.Failed(SendRefusal.SendFailed)))
        runCurrent()

        controller.retrySend(sendId)
        runCurrent()

        assertEquals(2, messaging.sent.size)
        assertEquals(messaging.sent[0], messaging.sent[1])
        assertEquals(listOf(sendId), messaging.acknowledged)
    }

    @Test
    fun dismissSend_whilePreparing_acknowledgesTheSend() = runTest {
        val messaging = FakeMessagingService()
        val controller = started(messaging)
        messaging.report(report(OutgoingSendState.Preparing))
        runCurrent()

        controller.dismissSend(sendId)
        runCurrent()

        assertEquals(listOf(sendId), messaging.acknowledged)
    }

    @Test
    fun send_textOnly_isAcceptedAtOnceAndShowsAPendingRow() = runTest {
        val messaging = FakeMessagingService()
        messaging.sendResult = { SendMessageResult.Preparing(sendId) }
        val controller = started(messaging)
        var accepted = 0

        controller.send("hello", maxBytes = 1000) { accepted++ }

        assertEquals(1, accepted)
        assertEquals(listOf("hello"), controller.state.value.pending.map { it.text })
    }

    @Test
    fun send_overTheLimit_isNotAcceptedAndKeepsTheTextForTheCaller() = runTest {
        val messaging = FakeMessagingService()
        val controller = started(messaging)
        var accepted = 0

        controller.send("x".repeat(11), maxBytes = 10) { accepted++ }
        runCurrent()

        assertEquals(0, accepted)
        assertTrue(messaging.sent.isEmpty())
        assertTrue(controller.state.value.sendError != null)
    }

    @Test
    fun send_withFilesPreparing_isAcceptedOnlyOnceTheServiceTookIt() = runTest {
        val messaging = FakeMessagingService()
        messaging.sendResult = { SendMessageResult.Preparing(sendId) }
        val controller = started(messaging)
        controller.attach(listOf(file), keepCopyMaxBytes = 1000)
        var accepted = 0

        controller.send("hello", maxBytes = 1000) { accepted++ }
        assertEquals(0, accepted)
        runCurrent()

        assertEquals(1, accepted)
    }

    @Test
    fun send_refusedWithFiles_isNotAccepted() = runTest {
        val messaging = FakeMessagingService()
        messaging.sendResult = { SendMessageResult.Refused(SendRefusal.NotMember) }
        val controller = started(messaging)
        controller.attach(listOf(file), keepCopyMaxBytes = 1000)
        var accepted = 0

        controller.send("hello", maxBytes = 1000) { accepted++ }
        runCurrent()

        assertEquals(0, accepted)
    }

    @Test
    fun displayItems_localIdKnownOnlyLater_stillReplacesThePendingRow() = runTest {
        val messaging = FakeMessagingService()
        messaging.sendResult = { error("offline") }
        localId = null
        val controller = started(messaging)
        controller.send("hello", maxBytes = 1000)
        runCurrent()
        assertTrue(controller.state.value.pending.single().state is PendingState.Failed)

        localId = me
        messaging.window.items.value = listOf(landed(MessageId(Uuid.random())))
        runCurrent()

        assertTrue(controller.state.value.pending.isEmpty())
    }
}

