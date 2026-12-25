package org.yapyap.gui.screens.settings

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.runtime.globalevent.GlobalEventRefusal
import org.yapyap.orchestrator.runtime.push.AlertTargetRefusal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class AlertPushControllerTest {
    private val push = FakePushService()
    private val notices = mutableListOf<AlertPushNotice>()

    private fun TestScope.filled(address: String = "https://api.day.app/KEY/") =
        AlertPushController(backgroundScope, push) { notices += it }.also {
            it.openForm()
            it.edit(address)
        }

    @Test
    fun submit_anAddress_registersItsEndpoint_andCloses() = runTest {
        val controller = filled()

        controller.submit("YapYap", "New")
        runCurrent()

        val endpoint = BarkAddress("api.day.app", "KEY").endpoint("YapYap", "New")
        assertEquals(listOf<PublishedTarget>(PublishedTarget.Alert(endpoint)), push.published)
        assertNull(controller.state.value.form)
        assertEquals(listOf<AlertPushNotice>(AlertPushNotice.TurnedOn), notices)
    }

    @Test
    fun submit_noAddress_sendsNothing() = runTest {
        val controller = filled("not an address")

        controller.submit("YapYap", "New")
        runCurrent()

        assertTrue(push.published.isEmpty())
        assertEquals(true, controller.state.value.form?.malformed)
    }

    @Test
    fun submit_refused_keepsTheFormWithTheReason_untilAnEdit() = runTest {
        push.alertRefusal = AlertTargetRefusal.EndpointRefused
        val controller = filled()

        controller.submit("YapYap", "New")
        runCurrent()
        assertEquals(AlertTargetRefusal.EndpointRefused, controller.state.value.form?.refusal)

        controller.edit("https://api.day.app/OTHER")
        assertNull(controller.state.value.form?.refusal)
        assertTrue(notices.isEmpty())
    }

    @Test
    fun turnOff_clearsTheTarget_orTellsWhyNot() = runTest {
        val controller = filled()
        controller.submit("YapYap", "New")
        runCurrent()

        push.refusal = GlobalEventRefusal.NotReady
        controller.turnOff()
        runCurrent()
        assertEquals(AlertPushNotice.Refused(GlobalEventRefusal.NotReady), notices.last())

        push.refusal = null
        controller.turnOff()
        runCurrent()
        assertEquals(PublishedTarget.None, push.target)
        assertEquals(AlertPushNotice.TurnedOff, notices.last())
    }
}
