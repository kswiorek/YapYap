@file:OptIn(ExperimentalCoroutinesApi::class)

package org.yapyap.gui.state

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.uuid.Uuid
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.runtime.message.SendMessageResult
import org.yapyap.protocol.MessageId

class ChatControllerReplyTest {

    private val quotedId = MessageId(Uuid.random())

    private fun TestScope.fixture() = ChatFixture(this)

    @Test
    fun send_withAReplyTarget_passesItToTheService() = runTest {
        val f = fixture()
        f.messaging.sendResult = { SendMessageResult.Preparing(Uuid.random()) }
        val controller = f.started()

        controller.send("hello", maxBytes = 1000, replyTo = quotedId)
        runCurrent()

        assertEquals(quotedId, f.messaging.sent.single().replyTo)
    }
}
