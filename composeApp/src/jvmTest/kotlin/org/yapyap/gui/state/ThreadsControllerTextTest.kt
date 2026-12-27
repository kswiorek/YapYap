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
import org.yapyap.orchestrator.runtime.message.SendMessageResult
import org.yapyap.orchestrator.runtime.message.SendRefusal
import org.yapyap.protocol.MessageId

class ThreadsControllerTextTest {

    private fun TestScope.fixture() = ThreadsFixture(this)

    @Test
    fun send_refused_keepsTheNameAndTextWithTheCaller() = runTest {
        val f = fixture()
        val controller = f.started()
        f.messaging.sendResult = { SendMessageResult.Refused(SendRefusal.NotMember) }
        controller.openThread(f.root, "Plans")
        runCurrent()
        var accepted = false

        controller.send("first", 1000) { accepted = true }
        runCurrent()

        assertFalse(accepted)
        f.errors.next()
        assertEquals(1, f.errors.all.size)
        assertTrue(controller.state.value.open!!.naming)
    }

    @Test
    fun jumpTo_messageTheThreadCannotShow_reportsIt() = runTest {
        val f = fixture()
        f.messaging.threadWindow.jumpResult = false
        val controller = f.started()
        controller.openThread(f.root, null)
        runCurrent()

        controller.jumpTo(MessageId(Uuid.random()))
        runCurrent()

        f.errors.next()
        assertEquals(1, f.errors.all.size)
        assertNull(controller.state.value.open?.scrollTarget)
    }
}
