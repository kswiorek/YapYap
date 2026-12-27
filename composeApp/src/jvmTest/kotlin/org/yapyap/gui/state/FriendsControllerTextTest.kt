@file:OptIn(ExperimentalCoroutinesApi::class)

package org.yapyap.gui.state

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.gui.session.ToastKind
import org.yapyap.orchestrator.runtime.friend.FriendRefusal

class FriendsControllerTextTest {

    private fun TestScope.fixture() = FriendsFixture(this)

    @Test
    fun action_refused_showsTheRefusalAsAnErrorToast() = runTest {
        val f = fixture()
        f.service.refusal = FriendRefusal.NOT_APPLICABLE
        f.controller.request(f.alice)
        runCurrent()
        val (text, kind) = awaitSignal { f.toasts.receive() }
        assertEquals(ToastKind.Error, kind)
        assertTrue(text.isNotBlank())
    }

    @Test
    fun action_failing_showsAFixedErrorToast() = runTest {
        val f = fixture()
        f.service.failure = IllegalStateException("boom")
        f.controller.block(f.alice)
        runCurrent()
        val (text, kind) = awaitSignal { f.toasts.receive() }
        assertEquals(ToastKind.Error, kind)
        assertTrue("boom" !in text && text.isNotBlank())
    }
}
