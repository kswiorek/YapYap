package org.yapyap.gui.state

import kotlin.test.Test
import kotlin.test.assertNull
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.message.SendRefusal

class MarkControllerTextTest {

    private fun TestScope.fixture() = MarkFixture(this)

    @Test
    fun flush_refusedByTheCore_reportsItAndDropsTheWish() = runTest {
        val f = fixture()
        f.messaging.markResult = Outcome.Refused(SendRefusal.NotPermitted)

        f.controller.setPin(f.target, add = true, published = false)
        f.passWindow()

        f.errors.next()
        assertNull(f.controller.marks.value[MarkKey.Pin(f.target)])
    }
}
