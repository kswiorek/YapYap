@file:OptIn(ExperimentalCoroutinesApi::class)

package org.yapyap.gui.state

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.uuid.Uuid
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.protocol.MessageId

class ChatControllerJumpTextTest {

    private val target = MessageId(Uuid.random())

    private fun TestScope.fixture() = ChatFixture(this)

    @Test
    fun jumpTo_messageTheWindowCannotShow_reportsItAndScrollsNowhere() = runTest {
        val f = fixture()
        f.messaging.window.jumpResult = false
        val controller = f.started()

        controller.jumpTo(target)
        runCurrent()

        f.errors.next()
        assertEquals(1, f.errors.all.size)
        assertNull(controller.state.value.scrollTarget)
        assertNull(controller.state.value.highlighted)
    }
}
