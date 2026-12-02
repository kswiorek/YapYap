package org.yapyap.gui.state

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.orchestrator.runtime.message.SendMessageResult
import org.yapyap.orchestrator.runtime.message.SendRefusal
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Instant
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

    private fun quoted() =
        MessageDisplayItem.Text(quotedId, AccountId("bob"), Instant.fromEpochMilliseconds(0), "q", emptyList())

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

    @Test
    fun requestQuote_fetchesAMessageTheWindowLacks_once() = runTest {
        val messaging = FakeMessagingService()
        messaging.messages[quotedId] = quoted()
        val controller = started(messaging)

        controller.requestQuote(quotedId, emptyList())
        controller.requestQuote(quotedId, emptyList())
        runCurrent()

        assertEquals("q", controller.state.value.quotes[quotedId]?.text)
    }

    @Test
    fun requestQuote_ofAnUnknownMessage_recordsANullEntry() = runTest {
        val controller = started(FakeMessagingService())

        controller.requestQuote(quotedId, emptyList())
        runCurrent()

        assertEquals(true, quotedId in controller.state.value.quotes)
        assertNull(controller.state.value.quotes[quotedId])
    }

    @Test
    fun requestQuote_ofAMessageInTheWindow_fetchesNothing() = runTest {
        val controller = started(FakeMessagingService())

        controller.requestQuote(quotedId, listOf(quoted()))
        runCurrent()

        assertEquals(emptyMap(), controller.state.value.quotes)
    }
}
