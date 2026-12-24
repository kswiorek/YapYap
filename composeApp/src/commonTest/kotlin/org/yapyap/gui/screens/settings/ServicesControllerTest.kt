package org.yapyap.gui.screens.settings

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.runtime.hosting.HostedIceServer
import org.yapyap.orchestrator.runtime.hosting.HostingRefusal
import org.yapyap.protocol.envelopes.FcmClientConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ServicesControllerTest {
    private val hosting = FakeHostingService()
    private val notices = mutableListOf<ServicesNotice>()

    private val config = FcmClientConfig("my-network-push", "1:1234567890:android:abc", "AIza-key", "1234567890")

    private fun TestScope.controller() = ServicesController(backgroundScope, hosting) { notices += it }

    /** A controller with the setup form open and filled in with [config] and a key of [keyProject]. */
    private fun TestScope.filled(keyProject: String = config.projectId): ServicesController = controller().also {
        it.openGateway(null)
        it.editGateway { form ->
            form.copy(
                projectId = config.projectId,
                applicationId = config.applicationId,
                apiKey = config.apiKey,
                gcmSenderId = config.gcmSenderId,
                serviceAccountJson = serviceAccountJson(keyProject),
            )
        }
    }

    @Test
    fun submitGateway_malformedKeyFile_sendsNothing() = runTest {
        val controller = filled()
        controller.editGateway { it.copy(serviceAccountJson = "{\"type\": \"service_account\"") }

        controller.submitGateway()
        runCurrent()

        val form = assertNotNull(controller.state.value.gatewayForm)
        assertEquals(ServiceAccountCheck.Malformed, form.keyCheck)
        assertFalse(form.complete)
        assertTrue(hosting.calls.isEmpty())
    }

    @Test
    fun submitGateway_keyOfAnotherProject_namesIt_andLetsGoogleDecide() = runTest {
        val controller = filled(keyProject = "someone-elses-project")
        assertEquals("someone-elses-project", controller.state.value.gatewayForm?.otherKeyProject)

        controller.submitGateway()
        runCurrent()

        assertEquals(
            listOf<HostingCall>(HostingCall.SetPushGateway(config, serviceAccountJson("someone-elses-project"))),
            hosting.calls,
        )
    }

    @Test
    fun submitGateway_blankIdentifier_sendsNothing() = runTest {
        val controller = filled()
        controller.editGateway { it.copy(apiKey = " ") }

        controller.submitGateway()
        runCurrent()

        assertTrue(hosting.calls.isEmpty())
    }

    @Test
    fun submitGateway_completeForm_configuresWithTrimmedIdentifiers_andCloses() = runTest {
        val controller = filled()
        controller.editGateway { it.copy(projectId = " ${config.projectId} ", gcmSenderId = "${config.gcmSenderId}\n") }

        controller.submitGateway()
        runCurrent()

        assertEquals(
            listOf<HostingCall>(HostingCall.SetPushGateway(config, serviceAccountJson())),
            hosting.calls,
        )
        assertNull(controller.state.value.gatewayForm)
        assertFalse(controller.state.value.busy)
        assertEquals(listOf<ServicesNotice>(ServicesNotice.Saved(HostedService.PushGateway)), notices)
    }

    @Test
    fun submitGateway_accessDeniedByGoogle_keepsTheFormWithTheRefusal() = runTest {
        hosting.refusal = HostingRefusal.AccessDenied
        val controller = filled()

        controller.submitGateway()
        runCurrent()

        assertEquals(HostingRefusal.AccessDenied, controller.state.value.gatewayForm?.refusal)
        assertTrue(notices.isEmpty())
        assertNull(hosting.services.value?.pushGateway)
    }

    @Test
    fun edit_afterARefusal_clearsIt() = runTest {
        hosting.refusal = HostingRefusal.InvalidServiceAccountJson
        val controller = filled()
        controller.submitGateway()
        runCurrent()

        controller.editGateway { it.copy(serviceAccountJson = serviceAccountJson()) }

        assertNull(controller.state.value.gatewayForm?.refusal)
    }

    @Test
    fun submitGateway_callThrows_keepsTheFormAndReportsTheFailure() = runTest {
        hosting.failure = IllegalStateException("disk full")
        val controller = filled()

        controller.submitGateway()
        runCurrent()

        assertNotNull(controller.state.value.gatewayForm)
        assertFalse(controller.state.value.busy)
        assertEquals(listOf<ServicesNotice>(ServicesNotice.Failed("disk full")), notices)
    }

    @Test
    fun submitGateway_whileACallIsUnderWay_isIgnored_andTheFormStaysOpen() = runTest {
        val gate = CompletableDeferred<Unit>()
        hosting.gate = gate
        val controller = filled()
        controller.submitGateway()
        runCurrent()
        assertTrue(controller.state.value.busy)

        controller.submitGateway()
        controller.closeForm()
        runCurrent()
        assertEquals(1, hosting.calls.size)
        assertNotNull(controller.state.value.gatewayForm)

        gate.complete(Unit)
        runCurrent()
        assertFalse(controller.state.value.busy)
        assertNull(controller.state.value.gatewayForm)
    }

    @Test
    fun openGateway_withTheIdentifiersPublished_fillsThemButNotTheKey() = runTest {
        val controller = controller()

        controller.openGateway(config)

        val form = assertNotNull(controller.state.value.gatewayForm)
        assertEquals(config.projectId, form.projectId)
        assertEquals(config.applicationId, form.applicationId)
        assertEquals(config.apiKey, form.apiKey)
        assertEquals(config.gcmSenderId, form.gcmSenderId)
        assertEquals(ServiceAccountCheck.Empty, form.keyCheck)
        assertFalse(form.complete)
    }

    @Test
    fun fillFromGoogleServices_fillsTheFourIdentifiers() = runTest {
        val controller = controller()
        controller.openGateway(null)

        controller.fillFromGoogleServices(
            """{"project_info": {"project_number": "1234567890", "project_id": "my-network-push"}, "client": [
                {"client_info": {"mobilesdk_app_id": "1:1234567890:android:abc",
                "android_client_info": {"package_name": "org.yapyap"}}, "api_key": [{"current_key": "AIza-key"}]}]}""",
        )

        val form = assertNotNull(controller.state.value.gatewayForm)
        assertEquals(config, form.toConfig())
        assertFalse(form.googleServicesUnreadable)
    }

    @Test
    fun fillFromGoogleServices_anotherFile_marksItUnreadable_andKeepsTheFields() = runTest {
        val controller = filled()

        controller.fillFromGoogleServices(serviceAccountJson())

        val form = assertNotNull(controller.state.value.gatewayForm)
        assertTrue(form.googleServicesUnreadable)
        assertEquals(config.projectId, form.projectId)
    }

    @Test
    fun confirmRemoval_turnsTheGatewayOff() = runTest {
        hosting.setPushGateway(config, serviceAccountJson())
        hosting.calls.clear()
        val controller = controller()
        controller.askRemoval(HostedService.PushGateway)

        controller.confirmRemoval()
        runCurrent()

        assertEquals(listOf<HostingCall>(HostingCall.RemovePushGateway), hosting.calls)
        assertNull(hosting.services.value?.pushGateway)
        assertEquals(listOf<ServicesNotice>(ServicesNotice.Removed(HostedService.PushGateway)), notices)
    }

    @Test
    fun confirmRemoval_refused_reportsTheRefusal() = runTest {
        hosting.refusal = HostingRefusal.FileUnreadable
        val controller = controller()
        controller.askRemoval(HostedService.PushGateway)

        controller.confirmRemoval()
        runCurrent()

        assertEquals(listOf<ServicesNotice>(ServicesNotice.Refused(HostingRefusal.FileUnreadable)), notices)
    }

    @Test
    fun cancelRemoval_changesNothing() = runTest {
        val controller = controller()
        controller.askRemoval(HostedService.PushGateway)

        controller.cancelRemoval()
        controller.confirmRemoval()
        runCurrent()

        assertTrue(hosting.calls.isEmpty())
    }

    @Test
    fun gatewayForm_toString_leavesTheKeyOut() {
        val form = GatewayForm(projectId = "my-network-push", serviceAccountJson = serviceAccountJson())

        assertFalse("PRIVATE KEY" in form.toString())
        assertFalse("PRIVATE KEY" in ServicesUiState(gatewayForm = form).toString())
    }

    @Test
    fun submitIceServer_severalAddresses_sendsThemTrimmed_andCloses() = runTest {
        val controller = controller()
        controller.openIceServer(null)
        assertFalse(assertNotNull(controller.state.value.iceServerForm).complete)
        controller.editIceServer {
            it.copy(addresses = " turn:relay.example:3478,  stun:relay.example ", username = "user ", credential = " secret")
        }

        controller.submitIceServer()
        runCurrent()

        val server = HostedIceServer(listOf("turn:relay.example:3478", "stun:relay.example"), "user", "secret")
        assertEquals(listOf<HostingCall>(HostingCall.SetIceServer(server)), hosting.calls)
        assertNull(controller.state.value.iceServerForm)
        assertEquals(listOf<ServicesNotice>(ServicesNotice.Saved(HostedService.IceServer)), notices)
    }

    @Test
    fun submitIceServer_refused_keepsTheFormUntilItIsEdited() = runTest {
        hosting.refusal = HostingRefusal.InvalidIceServer
        val controller = controller()
        controller.openIceServer(HostedIceServer(listOf("turn:relay.example"), "user", null))

        controller.submitIceServer()
        runCurrent()
        assertEquals(HostingRefusal.InvalidIceServer, controller.state.value.iceServerForm?.refusal)

        controller.editIceServer { it.copy(credential = "secret") }
        assertEquals(IceServerForm("turn:relay.example", "user", "secret"), controller.state.value.iceServerForm)
    }

    @Test
    fun confirmRemoval_iceServer_removesOnlyIt() = runTest {
        val controller = controller()
        controller.askRemoval(HostedService.IceServer)

        controller.confirmRemoval()
        runCurrent()

        assertEquals(listOf<HostingCall>(HostingCall.RemoveIceServer), hosting.calls)
        assertEquals(listOf<ServicesNotice>(ServicesNotice.Removed(HostedService.IceServer)), notices)
    }
}
