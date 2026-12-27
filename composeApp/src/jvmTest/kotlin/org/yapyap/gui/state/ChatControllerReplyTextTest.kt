@file:OptIn(ExperimentalCoroutinesApi::class)

package org.yapyap.gui.state

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.uuid.Uuid
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.runtime.message.SendMessageResult
import org.yapyap.orchestrator.runtime.message.SendRefusal
import org.yapyap.protocol.MessageId

class ChatControllerReplyTextTest {

    private val quotedId = MessageId(Uuid.random())

    private fun TestScope.fixture() = ChatFixture(this)

    @Test
    fun retryPending_keepsTheReplyTarget() = runTest {
        val f = fixture()
        f.messaging.sendResult = { SendMessageResult.Refused(SendRefusal.HistoryIncomplete) }
        val controller = f.started()
        controller.send("hello", maxBytes = 1000, replyTo = quotedId)
        awaitSignal { controller.state.first { it.pending.singleOrNull()?.state is PendingState.Failed } }
        f.messaging.sent.clear()

        controller.retryPending(controller.state.value.pending.single().localKey, maxBytes = 1000)
        runCurrent()

        assertEquals(quotedId, f.messaging.sent.single().replyTo)
    }
}
