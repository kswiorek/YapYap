package org.yapyap.gui.state

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.runtime.message.SendMessageResult
import org.yapyap.orchestrator.runtime.message.SendRefusal
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.uuid.Uuid

@OptIn(ExperimentalCoroutinesApi::class)
class ChatControllerReplyTest {
    private val room = RoomId(Uuid.random())
    private val quotedId = MessageId(Uuid.random())

    private fun TestScope.started(messaging: FakeMessagingService) =
        ChatController(backgroundScope, messaging, room, { AccountId("me") }, { null }) { }.also {
            it.start()
            runCurrent()
        }

    @Test
    fun send_withAReplyTarget_passesItToTheService() = runTest {
        val messaging = FakeMessagingService()
        messaging.sendResult = { SendMessageResult.Preparing(Uuid.random()) }
        val controller = started(messaging)

        controller.send("hello", maxBytes = 1000, replyTo = quotedId)
        runCurrent()

        assertEquals(quotedId, messaging.sent.single().replyTo)
    }

    @Test
    fun retryPending_keepsTheReplyTarget() = runTest {
        val messaging = FakeMessagingService()
        messaging.sendResult = { SendMessageResult.Refused(SendRefusal.HistoryIncomplete) }
        val controller = started(messaging)
        controller.send("hello", maxBytes = 1000, replyTo = quotedId)
        runCurrent()
        messaging.sent.clear()

        controller.retryPending(controller.state.value.pending.single().localKey, maxBytes = 1000)
        runCurrent()

        assertEquals(quotedId, messaging.sent.single().replyTo)
    }
}
