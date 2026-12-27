package org.yapyap.orchestrator.runtime.push

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.OnboardingState
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.ServiceWorld
import org.yapyap.orchestrator.dag.DagException
import org.yapyap.orchestrator.fold.global.IdentityStateChange
import org.yapyap.orchestrator.push.AlertEndpointAnswer
import org.yapyap.orchestrator.push.FCM_CONFIG
import org.yapyap.orchestrator.push.FakeAlertEndpoints
import org.yapyap.orchestrator.push.GATEWAY_ACCOUNT
import org.yapyap.orchestrator.push.GATEWAY_DEVICE
import org.yapyap.orchestrator.push.LOCAL_ACCOUNT
import org.yapyap.orchestrator.push.LOCAL_DEVICE
import org.yapyap.orchestrator.push.OTHER_GATEWAY_DEVICE
import org.yapyap.orchestrator.push.PROJECT_ID
import org.yapyap.orchestrator.push.PhoneHandover
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.globalevent.GlobalEventRefusal
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.DeviceService
import org.yapyap.protocol.envelopes.PushTarget
import org.yapyap.routing.router.PushGatewayFailure
import org.yapyap.routing.router.PushGatewayStats
import org.yapyap.testfixtures.FakeOwnDevices
import org.yapyap.testfixtures.FakePush
import org.yapyap.testfixtures.GlobalPublish
import org.yapyap.testfixtures.quietReadTracker
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class DefaultPushServiceTest {

    private val p256dh = ByteArray(65) { if (it == 0) 4 else it.toByte() }
    private val auth = ByteArray(16) { it.toByte() }

    private val world = ServiceWorld(localAccount = LOCAL_ACCOUNT, localDevice = LOCAL_DEVICE)
    private val store = world.stores.identity
    private val push = FakePush()
    private val onboarding = MutableStateFlow(OnboardingState.IDLE)
    private val ownDevices = FakeOwnDevices()
    private val alertEndpoints = FakeAlertEndpoints()
    private val service = DefaultPushService(
        identityReader = store,
        projector = world.globalEvents,
        localIdentity = world.identities,
        onboardingState = onboarding,
        push = push,
        alertEndpoints = alertEndpoints,
        ownDevices = ownDevices,
        phoneHandover = PhoneHandover(ownDevices, push, quietReadTracker(), MutableStateFlow(OrchestratorConfig())),
    )

    @AfterTest
    fun closeWorld() = world.close()

    /** A publish commits straight into the store, as the fold would, and announces the change. */
    private suspend fun commit(publish: GlobalPublish) {
        val change = when (publish) {
            is GlobalPublish.DeviceServices -> {
                store.replaceDeviceServices(LOCAL_DEVICE, publish.services)
                IdentityStateChange.DeviceServicesChanged(LOCAL_DEVICE)
            }

            is GlobalPublish.Target -> {
                store.setDevicePushTarget(LOCAL_DEVICE, publish.target)
                IdentityStateChange.PushTargetChanged(LOCAL_DEVICE)
            }

            else -> error("the push service publishes no $publish")
        }
        world.globalEvents.emit(change)
    }

    /**
     * This device, and Gina offering the same Firebase project on [GATEWAY_DEVICE] and [OTHER_GATEWAY_DEVICE]. This
     * device stays provisional unless [confirmed].
     */
    private suspend fun TestScope.setUp(confirmed: Boolean = true, start: Boolean = true) {
        world.local(provisional = !confirmed, name = "Lou")
        world.account(GATEWAY_ACCOUNT, name = "Gina")
        for (device in listOf(GATEWAY_DEVICE, OTHER_GATEWAY_DEVICE)) {
            world.device(GATEWAY_ACCOUNT, device, DeviceType.HEADLESS)
            store.replaceDeviceServices(device, listOf(DeviceService.PushGateway(FCM_CONFIG)))
        }
        world.globalEvents.afterPublish = ::commit
        if (start) {
            service.start(backgroundScope)
            runCurrent()
        }
    }

    private fun publishedTargets() = world.globalEvents.publishedOf<GlobalPublish.Target>().map { it.target }

    private fun unifiedPush(endpoint: String = "https://ntfy.sh/upAbC123?up=1") =
        PushTarget.UnifiedPush(endpoint, p256dh, auth)

    @Test
    fun registerFcmTarget_gatewayOffersFcm_publishesTheTarget_andTheViewFollows() = runTest {
        setUp()

        val outcome = service.registerFcmTarget(PROJECT_ID, "token-1")
        runCurrent()

        assertEquals(Outcome.Published, outcome)
        assertEquals(listOf<PushTarget?>(PushTarget.Fcm(PROJECT_ID, "token-1")), publishedTargets())
        assertEquals(LocalPushTargetView.Fcm(PROJECT_ID), service.localTarget.value)
    }

    @Test
    fun registerFcmTarget_sameTargetTwice_appendsOneEvent() = runTest {
        setUp()

        service.registerFcmTarget(PROJECT_ID, "token-1")
        val again = service.registerFcmTarget(PROJECT_ID, "token-1")

        assertEquals(Outcome.Published, again)
        assertEquals(1, publishedTargets().size)
    }

    @Test
    fun registerFcmTarget_newToken_publishesIt() = runTest {
        setUp()

        service.registerFcmTarget(PROJECT_ID, "token-1")
        service.registerFcmTarget(PROJECT_ID, "token-2")

        assertEquals(PushTarget.Fcm(PROJECT_ID, "token-2"), publishedTargets().last())
        assertEquals(2, publishedTargets().size)
    }

    @Test
    fun registerFcmTarget_projectNoActiveDeviceOffers_isRefusedAsNotEligible() = runTest {
        setUp()
        val refused = Outcome.Refused(GlobalEventRefusal.TargetNotEligible)

        assertEquals(refused, service.registerFcmTarget("another-project", "token-1"))
        store.tombstoneDevice(GATEWAY_DEVICE)
        assertEquals(Outcome.Published, service.registerFcmTarget(PROJECT_ID, "token-1"), "one provider is left")
        store.tombstoneDevice(OTHER_GATEWAY_DEVICE)

        assertEquals(refused, service.registerFcmTarget(PROJECT_ID, "token-2"))
    }

    @Test
    fun registerFcmTarget_whileOnboarding_isRefused() = runTest {
        setUp()
        onboarding.value = OnboardingState.SYNCING

        val outcome = service.registerFcmTarget(PROJECT_ID, "token-1")

        assertEquals(Outcome.Refused(GlobalEventRefusal.OnboardingActive), outcome)
    }

    @Test
    fun registerFcmTarget_deviceNotConfirmed_isRefusedAsNotReady() = runTest {
        setUp(confirmed = false)

        val outcome = service.registerFcmTarget(PROJECT_ID, "token-1")

        assertEquals(Outcome.Refused(GlobalEventRefusal.NotReady), outcome)
    }

    @Test
    fun registerFcmTarget_publishRefused_isRefusedAsNotReady() = runTest {
        setUp()
        world.globalEvents.onPublish = { throw DagException.FrontierUnavailable(RoomId.GLOBAL) }

        val outcome = service.registerFcmTarget(PROJECT_ID, "token-1")

        assertEquals(Outcome.Refused(GlobalEventRefusal.NotReady), outcome)
    }

    @Test
    fun registerUnifiedPushTarget_publishesIt_andShowsOnlyTheHost() = runTest {
        setUp()

        val outcome = service.registerUnifiedPushTarget(unifiedPush().endpointUrl, p256dh, auth)
        runCurrent()

        assertEquals(Outcome.Published, outcome)
        assertEquals(listOf<PushTarget?>(unifiedPush()), publishedTargets())
        assertEquals(LocalPushTargetView.UnifiedPush("ntfy.sh"), service.localTarget.value)
    }

    @Test
    fun registerUnifiedPushTarget_sameTargetTwice_appendsOneEvent() = runTest {
        setUp()

        service.registerUnifiedPushTarget(unifiedPush().endpointUrl, p256dh, auth)
        val again = service.registerUnifiedPushTarget(
            unifiedPush().endpointUrl,
            p256dh.copyOf(),
            auth.copyOf(),
        )

        assertEquals(Outcome.Published, again)
        assertEquals(1, publishedTargets().size)
    }

    @Test
    fun localTarget_endpointWithPortAndUserInfo_showsHostAndPort() = runTest {
        setUp()

        service.registerUnifiedPushTarget("https://up:secret@push.example.org:8443/wpush/v2/x", p256dh, auth)
        runCurrent()

        assertEquals(LocalPushTargetView.UnifiedPush("push.example.org:8443"), service.localTarget.value)
    }

    @Test
    fun clearPushTarget_noTarget_appendsNothing() = runTest {
        setUp()

        val outcome = service.clearPushTarget()

        assertEquals(Outcome.Published, outcome)
        assertTrue(publishedTargets().isEmpty())
    }

    @Test
    fun clearPushTarget_withTarget_publishesTheClear() = runTest {
        setUp()
        service.registerFcmTarget(PROJECT_ID, "token-1")

        service.clearPushTarget()
        runCurrent()

        assertEquals(null, publishedTargets().last())
        assertEquals(LocalPushTargetView.None, service.localTarget.value)
    }

    @Test
    fun gateways_atStart_listEveryOfferedGatewayWithItsOwner() = runTest {
        setUp()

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
            service.gateways.value,
        )
    }

    @Test
    fun gateways_untilFirstRead_areUnknown_andComeWithTheLocalTarget() = runTest {
        setUp(start = false)
        service.registerFcmTarget(PROJECT_ID, "token-1")
        assertNull(service.gateways.value)

        val targetSeen = async(UnconfinedTestDispatcher(testScheduler)) {
            service.gateways.filterNotNull().first()
            service.localTarget.value
        }
        service.start(backgroundScope)
        runCurrent()

        assertEquals(LocalPushTargetView.Fcm(PROJECT_ID), targetSeen.await())
    }

    @Test
    fun gateways_onAFoldChange_followTheCommittedServices() = runTest {
        setUp()

        store.replaceDeviceServices(GATEWAY_DEVICE, emptyList())
        world.globalEvents.emit(IdentityStateChange.DeviceServicesChanged(GATEWAY_DEVICE))
        runCurrent()

        assertEquals(listOf(OTHER_GATEWAY_DEVICE), service.gateways.value?.map { it.deviceId })
    }

    @Test
    fun localGateway_followsTheCommittedEntryAndTheRouterStats() = runTest {
        setUp()
        assertNull(service.localGateway.value)

        world.globalEvents.publishSetDeviceServices(listOf(DeviceService.PushGateway(FCM_CONFIG)))
        val at = Instant.fromEpochSeconds(1_800_000_000)
        val stats = PushGatewayStats(4, PushGatewayFailure.QUOTA_EXCEEDED, at)
        push.gatewayStats.value = stats
        runCurrent()

        assertEquals(stats, service.localGateway.value)
        assertTrue(service.gateways.value.orEmpty().any { it.deviceId == LOCAL_DEVICE })

        world.globalEvents.publishSetDeviceServices(emptyList())
        runCurrent()
        assertNull(service.localGateway.value)
    }

    @Test
    fun registerAlertTarget_serverAccepts_publishesTheTargetItTried() = runTest {
        setUp()

        val outcome = service.registerAlertTarget("https://push.example/KEY?title=YapYap")
        runCurrent()

        assertEquals(Outcome.Published, outcome)
        val target = PushTarget.Alert("https://push.example/KEY?title=YapYap")
        assertEquals(listOf<PushTarget?>(target), publishedTargets())
        assertEquals(listOf(target), alertEndpoints.tried)
        assertEquals(LocalPushTargetView.Alert("push.example"), service.localTarget.value)
    }

    @Test
    fun registerAlertTarget_sameEndpointTwice_triesTwice_andAppendsOneEvent() = runTest {
        setUp()

        repeat(2) { assertEquals(Outcome.Published, service.registerAlertTarget("https://push.example/KEY")) }

        assertEquals(2, alertEndpoints.tried.size)
        assertEquals(1, publishedTargets().size)
    }

    @Test
    fun registerAlertTarget_serverDoesNotAccept_publishesNothing() = runTest {
        setUp()
        val expected = mapOf(
            AlertEndpointAnswer.REFUSED to AlertTargetRefusal.EndpointRefused,
            AlertEndpointAnswer.UNKNOWN to AlertTargetRefusal.EndpointNotReached,
        )

        for ((answer, refusal) in expected) {
            alertEndpoints.answer = answer
            assertEquals(Outcome.Refused(refusal), service.registerAlertTarget("https://push.example/KEY"))
        }

        assertTrue(publishedTargets().isEmpty())
    }

    @Test
    fun registerAlertTarget_notAnHttpsAddress_isRefusedWithoutATrial() = runTest {
        setUp()

        for (endpoint in listOf("http://push.example/KEY", "")) {
            assertEquals(Outcome.Refused(AlertTargetRefusal.InvalidEndpoint), service.registerAlertTarget(endpoint))
        }

        assertTrue(alertEndpoints.tried.isEmpty())
    }

    @Test
    fun registerAlertTarget_deviceNotConfirmed_isRefusedWithoutATrial() = runTest {
        setUp(confirmed = false)

        val outcome = service.registerAlertTarget("https://push.example/KEY")

        assertEquals(Outcome.Refused(AlertTargetRefusal.NotPublished(GlobalEventRefusal.NotReady)), outcome)
        assertTrue(alertEndpoints.tried.isEmpty())
    }
}
