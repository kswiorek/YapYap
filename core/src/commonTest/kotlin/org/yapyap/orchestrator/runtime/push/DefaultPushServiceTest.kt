package org.yapyap.orchestrator.runtime.push

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.OnboardingState
import org.yapyap.orchestrator.fold.global.IdentityStateChange
import org.yapyap.orchestrator.push.FCM_CONFIG
import org.yapyap.orchestrator.push.FakePushGatewayKeys
import org.yapyap.orchestrator.push.GATEWAY_ACCOUNT
import org.yapyap.orchestrator.push.GATEWAY_DEVICE
import org.yapyap.orchestrator.push.LOCAL_DEVICE
import org.yapyap.orchestrator.push.OTHER_GATEWAY_DEVICE
import org.yapyap.orchestrator.push.PLAIN_DEVICE
import org.yapyap.orchestrator.push.PushSetupWorld
import org.yapyap.orchestrator.push.serviceAccount
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.globalevent.GlobalEventRefusal
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.DeviceService
import org.yapyap.protocol.envelopes.PushTarget
import org.yapyap.routing.router.PushGatewayFailure
import org.yapyap.routing.router.PushGatewayStats
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

class DefaultPushServiceTest {

    private val p256dh = ByteArray(65) { if (it == 0) 4 else it.toByte() }
    private val auth = ByteArray(16) { it.toByte() }

    private class Fixture(val world: PushSetupWorld, val onboarding: MutableStateFlow<OnboardingState>) {
        val service = DefaultPushService(
            identityReader = world.store,
            projector = world.projector,
            localIdentity = world.localIdentity,
            onboardingState = onboarding,
            pushGatewaySetup = world.setup,
            pushGateway = world.gateway,
        )
    }

    /** This device, and Gina offering an FCM gateway on [GATEWAY_DEVICE] and a WebPush one on [OTHER_GATEWAY_DEVICE]. */
    private suspend fun TestScope.fixture(confirmed: Boolean = true, start: Boolean = true): Fixture {
        val world = PushSetupWorld().also { it.seed(confirmed) }
        world.store.setDeviceServices(GATEWAY_DEVICE, listOf(DeviceService.PushGateway(FCM_CONFIG, null)))
        world.store.setDeviceServices(
            OTHER_GATEWAY_DEVICE,
            listOf(DeviceService.PushGateway(null, FakePushGatewayKeys.vapidPublicKeyOf(9))),
        )
        val f = Fixture(world, MutableStateFlow(OnboardingState.IDLE))
        if (start) {
            f.service.start(backgroundScope)
            runCurrent()
        }
        return f
    }

    private fun unifiedPush(gateway: PeerId? = null, endpoint: String = "https://ntfy.sh/upAbC123?up=1") =
        PushTarget.UnifiedPush(endpoint, p256dh, auth, gateway)

    @Test
    fun registerFcmTarget_gatewayOffersFcm_publishesTheTarget_andTheViewFollows() = runTest {
        val f = fixture()

        val outcome = f.service.registerFcmTarget(GATEWAY_DEVICE, "token-1")
        runCurrent()

        assertEquals(Outcome.Published, outcome)
        assertEquals(listOf<PushTarget?>(PushTarget.Fcm(GATEWAY_DEVICE, "token-1")), f.world.projector.publishedTargets)
        assertEquals(LocalPushTargetView.Fcm(GATEWAY_DEVICE), f.service.localTarget.value)
    }

    @Test
    fun registerFcmTarget_sameTargetTwice_appendsOneEvent() = runTest {
        val f = fixture()

        f.service.registerFcmTarget(GATEWAY_DEVICE, "token-1")
        val again = f.service.registerFcmTarget(GATEWAY_DEVICE, "token-1")

        assertEquals(Outcome.Published, again)
        assertEquals(1, f.world.projector.publishedTargets.size)
    }

    @Test
    fun registerFcmTarget_newToken_publishesIt() = runTest {
        val f = fixture()

        f.service.registerFcmTarget(GATEWAY_DEVICE, "token-1")
        f.service.registerFcmTarget(GATEWAY_DEVICE, "token-2")

        assertEquals(PushTarget.Fcm(GATEWAY_DEVICE, "token-2"), f.world.projector.publishedTargets.last())
        assertEquals(2, f.world.projector.publishedTargets.size)
    }

    @Test
    fun registerFcmTarget_deviceOffersNoGateway_isRefusedAsNotEligible() = runTest {
        val f = fixture()

        val outcome = f.service.registerFcmTarget(PLAIN_DEVICE, "token-1")

        assertEquals(Outcome.Refused(GlobalEventRefusal.TargetNotEligible), outcome)
        assertTrue(f.world.projector.publishedTargets.isEmpty())
    }

    @Test
    fun registerFcmTarget_gatewayOffersOnlyWebPush_isRefusedAsNotEligible() = runTest {
        val f = fixture()

        val outcome = f.service.registerFcmTarget(OTHER_GATEWAY_DEVICE, "token-1")

        assertEquals(Outcome.Refused(GlobalEventRefusal.TargetNotEligible), outcome)
    }

    @Test
    fun registerFcmTarget_unknownOrBannedDevice_isRefusedAsNotFound() = runTest {
        val f = fixture()
        f.world.store.tombstoneDevice(GATEWAY_DEVICE)

        assertEquals(
            Outcome.Refused(GlobalEventRefusal.TargetNotFound),
            f.service.registerFcmTarget(PeerId("nobody"), "token-1"),
        )
        assertEquals(
            Outcome.Refused(GlobalEventRefusal.TargetNotFound),
            f.service.registerFcmTarget(GATEWAY_DEVICE, "token-1"),
        )
    }

    @Test
    fun registerFcmTarget_whileOnboarding_isRefused() = runTest {
        val f = fixture()
        f.onboarding.value = OnboardingState.SYNCING

        val outcome = f.service.registerFcmTarget(GATEWAY_DEVICE, "token-1")

        assertEquals(Outcome.Refused(GlobalEventRefusal.OnboardingActive), outcome)
    }

    @Test
    fun registerFcmTarget_deviceNotConfirmed_isRefusedAsNotReady() = runTest {
        val f = fixture(confirmed = false)

        val outcome = f.service.registerFcmTarget(GATEWAY_DEVICE, "token-1")

        assertEquals(Outcome.Refused(GlobalEventRefusal.NotReady), outcome)
    }

    @Test
    fun registerFcmTarget_publishRefused_isRefusedAsNotReady() = runTest {
        val f = fixture()
        f.world.projector.refusal = PushSetupWorld.frontierUnavailable()

        val outcome = f.service.registerFcmTarget(GATEWAY_DEVICE, "token-1")

        assertEquals(Outcome.Refused(GlobalEventRefusal.NotReady), outcome)
    }

    @Test
    fun registerUnifiedPushTarget_withoutGateway_publishesIt_andShowsOnlyTheHost() = runTest {
        val f = fixture()

        val outcome = f.service.registerUnifiedPushTarget(unifiedPush().endpointUrl, p256dh, auth, null)
        runCurrent()

        assertEquals(Outcome.Published, outcome)
        assertEquals(listOf<PushTarget?>(unifiedPush()), f.world.projector.publishedTargets)
        assertEquals(LocalPushTargetView.UnifiedPush("ntfy.sh", null), f.service.localTarget.value)
    }

    @Test
    fun registerUnifiedPushTarget_sameTargetTwice_appendsOneEvent() = runTest {
        val f = fixture()

        f.service.registerUnifiedPushTarget(unifiedPush().endpointUrl, p256dh, auth, OTHER_GATEWAY_DEVICE)
        val again = f.service.registerUnifiedPushTarget(
            unifiedPush().endpointUrl,
            p256dh.copyOf(),
            auth.copyOf(),
            OTHER_GATEWAY_DEVICE,
        )

        assertEquals(Outcome.Published, again)
        assertEquals(1, f.world.projector.publishedTargets.size)
    }

    @Test
    fun registerUnifiedPushTarget_gatewayWithoutVapid_isRefusedAsNotEligible() = runTest {
        val f = fixture()

        val outcome = f.service.registerUnifiedPushTarget(unifiedPush().endpointUrl, p256dh, auth, GATEWAY_DEVICE)

        assertEquals(Outcome.Refused(GlobalEventRefusal.TargetNotEligible), outcome)
    }

    @Test
    fun localTarget_endpointWithPortAndUserInfo_showsHostAndPort() = runTest {
        val f = fixture()

        f.service.registerUnifiedPushTarget("https://up:secret@push.example.org:8443/wpush/v2/x", p256dh, auth, null)
        runCurrent()

        assertEquals(LocalPushTargetView.UnifiedPush("push.example.org:8443", null), f.service.localTarget.value)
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
        f.service.registerFcmTarget(GATEWAY_DEVICE, "token-1")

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
                    fcm = FcmGatewayPublicConfig(
                        FCM_CONFIG.projectId,
                        FCM_CONFIG.applicationId,
                        FCM_CONFIG.apiKey,
                        FCM_CONFIG.gcmSenderId,
                    ),
                    vapidPublicKey = null,
                ),
                PushGatewayView(
                    deviceId = OTHER_GATEWAY_DEVICE,
                    ownerAccountId = GATEWAY_ACCOUNT,
                    ownerDisplayName = "Gina",
                    fcm = null,
                    vapidPublicKey = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)
                        .encode(FakePushGatewayKeys.vapidPublicKeyOf(9)),
                ),
            ),
            f.service.gateways.value,
        )
    }

    @Test
    fun gateways_onAFoldChange_followTheCommittedServices() = runTest {
        val f = fixture()

        f.world.store.setDeviceServices(GATEWAY_DEVICE, emptyList())
        f.world.projector.emit(IdentityStateChange.DeviceServicesChanged(GATEWAY_DEVICE))
        runCurrent()

        assertEquals(listOf(OTHER_GATEWAY_DEVICE), f.service.gateways.value.map { it.deviceId })
    }

    @Test
    fun gateways_vapidKey_isUnpaddedBase64UrlOfTheUncompressedPoint() = runTest {
        val f = fixture()

        val key = f.service.gateways.value.single { it.deviceId == OTHER_GATEWAY_DEVICE }.vapidPublicKey

        assertEquals(87, key?.length)
    }

    @Test
    fun localGatewayStatus_followsTheCommittedEntryAndTheRouterStats() = runTest {
        val f = fixture()
        assertEquals(LocalPushGatewayStatus.Disabled, f.service.localGatewayStatus.value)

        f.service.configureFcmGateway(
            FCM_CONFIG.projectId,
            FCM_CONFIG.applicationId,
            FCM_CONFIG.apiKey,
            FCM_CONFIG.gcmSenderId,
            serviceAccount(),
        )
        val at = Instant.fromEpochSeconds(1_800_000_000)
        f.world.gateway.statsFlow.value = PushGatewayStats(4, PushGatewayFailure.QUOTA_EXCEEDED, at)
        runCurrent()

        assertEquals(
            LocalPushGatewayStatus.Active(
                fcmProjectId = FCM_CONFIG.projectId,
                hasVapid = true,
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
        f.service.enableVapidOnlyGateway()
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
            f.service.configureFcmGateway(
                FCM_CONFIG.projectId,
                FCM_CONFIG.applicationId,
                FCM_CONFIG.apiKey,
                FCM_CONFIG.gcmSenderId,
                serviceAccount(),
            ),
        )
        assertEquals(Outcome.Refused(PushGatewayConfigRefusal.NotOnboarded), f.service.enableVapidOnlyGateway())
        assertEquals(Outcome.Refused(GlobalEventRefusal.OnboardingActive), f.service.disableGateway())
        assertTrue(f.world.projector.publishedServices.isEmpty())
    }
}
