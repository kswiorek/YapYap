package org.yapyap.gui.screens.settings

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.runtime.globalevent.GlobalEventRefusal
import org.yapyap.orchestrator.runtime.push.FcmGatewayPublicConfig
import org.yapyap.orchestrator.runtime.push.LocalPushGatewayStatus
import org.yapyap.orchestrator.runtime.push.PushGatewayConfigRefusal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class PushGatewayControllerTest {
    private val push = FakePushService()
    private val notices = mutableListOf<GatewayNotice>()

    private val config = FcmGatewayPublicConfig("my-network-push", "1:1234567890:android:abc", "AIza-key", "1234567890")

    private fun TestScope.controller() = PushGatewayController(backgroundScope, push) { notices += it }

    /** A controller with the setup form open and filled in with [config] and a key of [keyProject]. */
    private fun TestScope.filled(keyProject: String = config.projectId): PushGatewayController = controller().also {
        it.openSetup(null)
        it.edit { form ->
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
    fun submit_malformedKeyFile_sendsNothing() = runTest {
        val controller = filled()
        controller.edit { it.copy(serviceAccountJson = "{\"type\": \"service_account\"") }

        controller.submit()
        runCurrent()

        val form = assertNotNull(controller.state.value.form)
        assertEquals(ServiceAccountCheck.Malformed, form.keyCheck)
        assertFalse(form.complete)
        assertTrue(push.gatewayCalls.isEmpty())
    }

    @Test
    fun submit_keyOfAnotherProject_sendsNothingAndNamesIt() = runTest {
        val controller = filled(keyProject = "someone-elses-project")

        controller.submit()
        runCurrent()

        val form = assertNotNull(controller.state.value.form)
        assertEquals("someone-elses-project", form.mismatchedKeyProject)
        assertFalse(form.complete)
        assertTrue(push.gatewayCalls.isEmpty())
    }

    @Test
    fun submit_blankIdentifier_sendsNothing() = runTest {
        val controller = filled()
        controller.edit { it.copy(apiKey = " ") }

        controller.submit()
        runCurrent()

        assertTrue(push.gatewayCalls.isEmpty())
    }

    @Test
    fun submit_completeForm_configuresWithTrimmedIdentifiers_andCloses() = runTest {
        val controller = filled()
        controller.edit { it.copy(projectId = " ${config.projectId} ", gcmSenderId = "${config.gcmSenderId}\n") }

        controller.submit()
        runCurrent()

        assertEquals(
            listOf<GatewayCall>(
                GatewayCall.ConfigureFcm(
                    config.projectId,
                    config.applicationId,
                    config.apiKey,
                    config.gcmSenderId,
                    serviceAccountJson(),
                ),
            ),
            push.gatewayCalls,
        )
        assertNull(controller.state.value.form)
        assertFalse(controller.state.value.busy)
        assertEquals(listOf<GatewayNotice>(GatewayNotice.Configured), notices)
    }

    @Test
    fun submit_projectIdMismatchFromTheCore_keepsTheFormWithTheRefusal() = runTest {
        push.configRefusal = PushGatewayConfigRefusal.ProjectIdMismatch
        val controller = filled()

        controller.submit()
        runCurrent()

        assertEquals(PushGatewayConfigRefusal.ProjectIdMismatch, controller.state.value.form?.refusal)
        assertTrue(notices.isEmpty())
        assertEquals(LocalPushGatewayStatus.Disabled, push.localGatewayStatus.value)
    }

    @Test
    fun edit_afterARefusal_clearsIt() = runTest {
        push.configRefusal = PushGatewayConfigRefusal.InvalidServiceAccountJson
        val controller = filled()
        controller.submit()
        runCurrent()

        controller.edit { it.copy(serviceAccountJson = serviceAccountJson()) }

        assertNull(controller.state.value.form?.refusal)
    }

    @Test
    fun submit_callThrows_keepsTheFormAndReportsTheFailure() = runTest {
        push.gatewayFailure = IllegalStateException("keyring went away")
        val controller = filled()

        controller.submit()
        runCurrent()

        assertNotNull(controller.state.value.form)
        assertFalse(controller.state.value.busy)
        assertEquals(listOf<GatewayNotice>(GatewayNotice.Failed("keyring went away")), notices)
    }

    @Test
    fun submit_whileACallIsUnderWay_isIgnored_andTheFormStaysOpen() = runTest {
        val gate = CompletableDeferred<Unit>()
        push.gatewayGate = gate
        val controller = filled()
        controller.submit()
        runCurrent()
        assertTrue(controller.state.value.busy)

        controller.submit()
        controller.closeSetup()
        runCurrent()
        assertEquals(1, push.gatewayCalls.size)
        assertNotNull(controller.state.value.form)

        gate.complete(Unit)
        runCurrent()
        assertFalse(controller.state.value.busy)
        assertNull(controller.state.value.form)
    }

    @Test
    fun openSetup_withTheIdentifiersPublished_fillsThemButNotTheKey() = runTest {
        val controller = controller()

        controller.openSetup(config)

        val form = assertNotNull(controller.state.value.form)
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
        controller.openSetup(null)

        controller.fillFromGoogleServices(
            """{"project_info": {"project_number": "1234567890", "project_id": "my-network-push"}, "client": [
                {"client_info": {"mobilesdk_app_id": "1:1234567890:android:abc",
                "android_client_info": {"package_name": "org.yapyap"}}, "api_key": [{"current_key": "AIza-key"}]}]}""",
        )

        val form = assertNotNull(controller.state.value.form)
        assertEquals(config, FcmGatewayPublicConfig(form.projectId, form.applicationId, form.apiKey, form.gcmSenderId))
        assertFalse(form.googleServicesUnreadable)
    }

    @Test
    fun fillFromGoogleServices_anotherFile_marksItUnreadable_andKeepsTheFields() = runTest {
        val controller = filled()

        controller.fillFromGoogleServices(serviceAccountJson())

        val form = assertNotNull(controller.state.value.form)
        assertTrue(form.googleServicesUnreadable)
        assertEquals(config.projectId, form.projectId)
    }

    @Test
    fun enableVapidOnly_fromAStoppedGateway_turnsItOnAtOnce() = runTest {
        val controller = controller()

        controller.enableVapidOnly()
        runCurrent()

        assertEquals(listOf<GatewayCall>(GatewayCall.EnableVapidOnly), push.gatewayCalls)
        assertEquals(listOf<GatewayNotice>(GatewayNotice.VapidOnly), notices)
    }

    @Test
    fun enableVapidOnly_refused_reportsTheRefusal() = runTest {
        push.configRefusal = PushGatewayConfigRefusal.KeyringUnavailable
        val controller = controller()

        controller.enableVapidOnly()
        runCurrent()

        assertEquals(
            listOf<GatewayNotice>(GatewayNotice.ConfigRefused(PushGatewayConfigRefusal.KeyringUnavailable)),
            notices,
        )
    }

    @Test
    fun confirm_dropFcm_runsTheGatewayForWebPushOnly() = runTest {
        val controller = controller()
        controller.ask(GatewayConfirm.DROP_FCM)
        assertEquals(GatewayConfirm.DROP_FCM, controller.state.value.confirming)

        controller.confirm()
        runCurrent()

        assertNull(controller.state.value.confirming)
        assertEquals(listOf<GatewayCall>(GatewayCall.EnableVapidOnly), push.gatewayCalls)
    }

    @Test
    fun confirm_disable_turnsTheGatewayOff() = runTest {
        push.localGatewayStatus.value = LocalPushGatewayStatus.Active("my-network-push", true, 3, null, null)
        val controller = controller()
        controller.ask(GatewayConfirm.DISABLE)

        controller.confirm()
        runCurrent()

        assertEquals(listOf<GatewayCall>(GatewayCall.Disable), push.gatewayCalls)
        assertEquals(LocalPushGatewayStatus.Disabled, push.localGatewayStatus.value)
        assertEquals(listOf<GatewayNotice>(GatewayNotice.Disabled), notices)
    }

    @Test
    fun confirm_disableRefused_reportsTheRefusal() = runTest {
        push.refusal = GlobalEventRefusal.OnboardingActive
        val controller = controller()
        controller.ask(GatewayConfirm.DISABLE)

        controller.confirm()
        runCurrent()

        assertEquals(listOf<GatewayNotice>(GatewayNotice.PublishRefused(GlobalEventRefusal.OnboardingActive)), notices)
    }

    @Test
    fun cancelConfirm_changesNothing() = runTest {
        val controller = controller()
        controller.ask(GatewayConfirm.DISABLE)

        controller.cancelConfirm()
        controller.confirm()
        runCurrent()

        assertTrue(push.gatewayCalls.isEmpty())
    }

    @Test
    fun gatewayForm_toString_leavesTheKeyOut() {
        val form = GatewayForm(projectId = "my-network-push", serviceAccountJson = serviceAccountJson())

        assertFalse("PRIVATE KEY" in form.toString())
        assertFalse("PRIVATE KEY" in PushGatewayUiState(form = form).toString())
    }
}
