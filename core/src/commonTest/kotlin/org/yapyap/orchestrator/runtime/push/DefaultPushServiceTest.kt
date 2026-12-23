package org.yapyap.orchestrator.runtime.push

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.OnboardingState
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.fold.global.IdentityStateChange
import org.yapyap.orchestrator.push.FCM_CONFIG
import org.yapyap.orchestrator.push.FakePushGatewayKeys
import org.yapyap.orchestrator.push.GATEWAY_ACCOUNT
import org.yapyap.orchestrator.push.GATEWAY_DEVICE
import org.yapyap.orchestrator.push.LOCAL_DEVICE
import org.yapyap.orchestrator.push.OTHER_GATEWAY_DEVICE
import org.yapyap.orchestrator.push.PLAIN_DEVICE
import org.yapyap.orchestrator.push.PROJECT_ID
import org.yapyap.orchestrator.push.PhoneHandover
import org.yapyap.orchestrator.push.PushSetupWorld
import org.yapyap.orchestrator.push.serviceAccount
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.globalevent.GlobalEventRefusal
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.DeviceService
import org.yapyap.protocol.envelopes.PushTarget
import org.yapyap.routing.router.PushGatewayFailure
import org.yapyap.routing.router.PushGatewayStats
import org.yapyap.testfixtures.FakeOwnDevices
import org.yapyap.testfixtures.NoopPresence
import org.yapyap.testfixtures.quietReadTracker
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

class DefaultPushServiceTest {

    private val p256dh = ByteArray(65) { if (it == 0) 4 else it.toByte() }
    private val auth = ByteArray(16) { it.toByte() }

    private class Fixture(val world: PushSetupWorld, val onboarding: MutableStateFlow<OnboardingState>) {
        private val ownDevices = FakeOwnDevices()
        val service = DefaultPushService(
            identityReader = world.store,
            projector = world.projector,
            localIdentity = world.localIdentity,
            onboardingState = onboarding,
            pushGatewaySetup = world.setup,
            pushGateway = world.gateway,
            presence = NoopPresence(),
            ownDevices = ownDevices,
            phoneHandover = PhoneHandover(ownDevices, quietReadTracker(), MutableStateFlow(OrchestratorConfig())),
        )
    }

    /** This device, and Gina offering the same Firebase project on [GATEWAY_DEVICE] and [OTHER_GATEWAY_DEVICE]. */
    private suspend fun TestScope.fixture(confirmed: Boolean = true, start: Boolean = true): Fixture {
        val world = PushSetupWorld().also { it.seed(confirmed) }
        for (device in listOf(GATEWAY_DEVICE, OTHER_GATEWAY_DEVICE)) {
            world.store.replaceDeviceServices(device, listOf(DeviceService.PushGateway(FCM_CONFIG)))
        }
        val f = Fixture(world, MutableStateFlow(OnboardingState.IDLE))
        if (start) {
            f.service.start(backgroundScope)
            runCurrent()
        }
        return f
    }

    private fun unifiedPush(endpoint: String = "https://ntfy.sh/upAbC123?up=1") =
        PushTarget.UnifiedPush(endpoint, p256dh, auth)

    @Test
    fun registerFcmTarget_gatewayOffersFcm_publishesTheTarget_andTheViewFollows() = runTest {
        val f = fixture()

        val outcome = f.service.registerFcmTarget(PROJECT_ID, "token-1")
        runCurrent()

        assertEquals(Outcome.Published, outcome)
        assertEquals(listOf<PushTarget?>(PushTarget.Fcm(PROJECT_ID, "token-1")), f.world.projector.publishedTargets)
        assertEquals(LocalPushTargetView.Fcm(PROJECT_ID), f.service.localTarget.value)
    }

    @Test
    fun registerFcmTarget_sameTargetTwice_appendsOneEvent() = runTest {
        val f = fixture()

        f.service.registerFcmTarget(PROJECT_ID, "token-1")
        val again = f.service.registerFcmTarget(PROJECT_ID, "token-1")

        assertEquals(Outcome.Published, again)
        assertEquals(1, f.world.projector.publishedTargets.size)
    }

    @Test
    fun registerFcmTarget_newToken_publishesIt() = runTest {
        val f = fixture()

        f.service.registerFcmTarget(PROJECT_ID, "token-1")
        f.service.registerFcmTarget(PROJECT_ID, "token-2")

        assertEquals(PushTarget.Fcm(PROJECT_ID, "token-2"), f.world.projector.publishedTargets.last())
        assertEquals(2, f.world.projector.publishedTargets.size)
    }

    @Test
    fun registerFcmTarget_projectNoActiveDeviceOffers_isRefusedAsNotEligible() = runTest {
        val f = fixture()
        val refused = Outcome.Refused(GlobalEventRefusal.TargetNotEligible)

        assertEquals(refused, f.service.registerFcmTarget("another-project", "token-1"))
        f.world.store.tombstoneDevice(GATEWAY_DEVICE)
        assertEquals(Outcome.Published, f.service.registerFcmTarget(PROJECT_ID, "token-1"), "one provider is left")
        f.world.store.tombstoneDevice(OTHER_GATEWAY_DEVICE)

        assertEquals(refused, f.service.registerFcmTarget(PROJECT_ID, "token-2"))
    }

    @Test
    fun registerFcmTarget_whileOnboarding_isRefused() = runTest {
        val f = fixture()
        f.onboarding.value = OnboardingState.SYNCING

        val outcome = f.service.registerFcmTarget(PROJECT_ID, "token-1")

        assertEquals(Outcome.Refused(GlobalEventRefusal.OnboardingActive), outcome)
    }

    @Test
    fun registerFcmTarget_deviceNotConfirmed_isRefusedAsNotReady() = runTest {
        val f = fixture(confirmed = false)

        val outcome = f.service.registerFcmTarget(PROJECT_ID, "token-1")

        assertEquals(Outcome.Refused(GlobalEventRefusal.NotReady), outcome)
    }

    @Test
    fun registerFcmTarget_publishRefused_isRefusedAsNotReady() = runTest {
        val f = fixture()
        f.world.projector.refusal = PushSetupWorld.frontierUnavailable()

        val outcome = f.service.registerFcmTarget(PROJECT_ID, "token-1")

        assertEquals(Outcome.Refused(GlobalEventRefusal.NotReady), outcome)
    }

    @Test
    fun registerUnifiedPushTarget_publishesIt_andShowsOnlyTheHost() = runTest {
        val f = fixture()

        val outcome = f.service.registerUnifiedPushTarget(unifiedPush().endpointUrl, p256dh, auth)
        runCurrent()

        assertEquals(Outcome.Published, outcome)
        assertEquals(listOf<PushTarget?>(unifiedPush()), f.world.projector.publishedTargets)
        assertEquals(LocalPushTargetView.UnifiedPush("ntfy.sh"), f.service.localTarget.value)
    }

    @Test
    fun registerUnifiedPushTarget_sameTargetTwice_appendsOneEvent() = runTest {
        val f = fixture()

        f.service.registerUnifiedPushTarget(unifiedPush().endpointUrl, p256dh, auth)
        val again = f.service.registerUnifiedPushTarget(
            unifiedPush().endpointUrl,
            p256dh.copyOf(),
            auth.copyOf(),
        )

        assertEquals(Outcome.Published, again)
        assertEquals(1, f.world.projector.publishedTargets.size)
    }

    @Test
    fun localTarget_endpointWithPortAndUserInfo_showsHostAndPort() = runTest {
        val f = fixture()

        f.service.registerUnifiedPushTarget("https://up:secret@push.example.org:8443/wpush/v2/x", p256dh, auth)
        runCurrent()

        assertEquals(LocalPushTargetView.UnifiedPush("push.example.org:8443"), f.service.localTarget.value)
    }

    @Test
    fun clearPushTarget_noTarget_appendsNothing() = runTest {
        val f = fixture()

        val outcome = f.service.clearPushTarget()

        assertEquals(Outcome.Published, outcome)
        assertTrue(f.world.projector.publishedTargets.isEmpty())
    }

    @Test
    fun clearPushTarget_withTarget_publishesTheClear() = runTest {
        val f = fixture()
        f.service.registerFcmTarget(PROJECT_ID, "token-1")

        f.service.clearPushTarget()
        runCurrent()

        assertEquals(null, f.world.projector.publishedTargets.last())
        assertEquals(LocalPushTargetView.None, f.service.localTarget.value)
    }

    @Test
    fun gateways_atStart_listEveryOfferedGatewayWithItsOwner() = runTest {
        val f = fixture()

        assertEquals(
            listOf(
                PushGatewayView(
                    deviceId = GATEWAY_DEVICE,
                    ownerAccountId = GATEWAY_ACCOUNT,
                    ownerDisplayName = "Gina",
                    fcm = FCM_CONFIG,
                ),
                PushGatewayView(
                    deviceId = OTHER_GATEWAY_DEVICE,
                    ownerAccountId = GATEWAY_ACCOUNT,
                    ownerDisplayName = "Gina",
                    fcm = FCM_CONFIG,
                ),
            ),
            f.service.gateways.value,
        )
    }

    @Test
    fun gateways_onAFoldChange_followTheCommittedServices() = runTest {
        val f = fixture()

        f.world.store.replaceDeviceServices(GATEWAY_DEVICE, emptyList())
        f.world.projector.emit(IdentityStateChange.DeviceServicesChanged(GATEWAY_DEVICE))
        runCurrent()

        assertEquals(listOf(OTHER_GATEWAY_DEVICE), f.service.gateways.value.map { it.deviceId })
    }

    @Test
    fun localGatewayStatus_followsTheCommittedEntryAndTheRouterStats() = runTest {
        val f = fixture()
        assertEquals(LocalPushGatewayStatus.Disabled, f.service.localGatewayStatus.value)

        f.service.configureFcmGateway(FCM_CONFIG, serviceAccount())
        val at = Instant.fromEpochSeconds(1_800_000_000)
        f.world.gateway.statsFlow.value = PushGatewayStats(4, PushGatewayFailure.QUOTA_EXCEEDED, at)
        runCurrent()

        assertEquals(
            LocalPushGatewayStatus.Active(
                fcmProjectId = FCM_CONFIG.projectId,
                wakesForwarded = 4,
                lastFailure = PushGatewayFailure.QUOTA_EXCEEDED,
                lastFailureAt = at,
            ),
            f.service.localGatewayStatus.value,
        )
        assertTrue(f.service.gateways.value.any { it.deviceId == LOCAL_DEVICE })
    }

    @Test
    fun disableGateway_runningGateway_turnsTheStatusOff() = runTest {
        val f = fixture()
        f.service.configureFcmGateway(FCM_CONFIG, serviceAccount())
        runCurrent()

        val outcome = f.service.disableGateway()
        runCurrent()

        assertEquals(Outcome.Published, outcome)
        assertEquals(LocalPushGatewayStatus.Disabled, f.service.localGatewayStatus.value)
    }

    @Test
    fun gatewayChanges_whileOnboarding_areRefusedBeforeTheSetup() = runTest {
        val f = fixture()
        f.onboarding.value = OnboardingState.AWAITING_INTRO

        assertEquals(
            Outcome.Refused(PushGatewayConfigRefusal.NotOnboarded),
            f.service.configureFcmGateway(FCM_CONFIG, serviceAccount()),
        )
        assertEquals(Outcome.Refused(GlobalEventRefusal.OnboardingActive), f.service.disableGateway())
        assertTrue(f.world.projector.publishedServices.isEmpty())
    }
}
