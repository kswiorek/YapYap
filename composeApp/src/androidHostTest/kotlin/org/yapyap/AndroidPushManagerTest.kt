package org.yapyap

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.unifiedpush.android.connector.FailedReason
import org.yapyap.gui.prefs.PushPrefs
import org.yapyap.gui.prefs.PushProviderChoice
import org.yapyap.gui.screens.settings.FakePushService
import org.yapyap.gui.screens.settings.PublishedTarget
import org.yapyap.orchestrator.runtime.globalevent.GlobalEventRefusal
import org.yapyap.protocol.PeerId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class AndroidPushManagerTest {
    private val store = MemoryPushRegistrationStore()
    private val prefs = MutableStateFlow(PushPrefs())
    private val unifiedPush = FakeUnifiedPushBridge()

    private fun TestScope.manager(fcm: FcmBridge?): AndroidPushManager =
        AndroidPushManager(backgroundScope, fcm, unifiedPush, store, prefs)

    /** Runs [manager] against [push] as a running node does, until the test ends or the returned job is cancelled. */
    private fun TestScope.run(manager: AndroidPushManager, push: FakePushService) =
        backgroundScope.launch { manager.reconcileWhileRunning(push) }.also { runCurrent() }

    @Test
    fun reconcile_autoWithFcmGateway_publishesFcmTargetAndSavesProject() = runTest {
        val fcm = FakeFcmBridge()
        val push = FakePushService(listOf(gateway("g1", fcm = PROJECT_A)))
        val manager = manager(fcm)

        run(manager, push)

        assertEquals(listOf(PROJECT_A), fcm.initialized)
        assertEquals(listOf<PublishedTarget>(PublishedTarget.Fcm(PeerId("g1"), "token-1")), push.published)
        assertEquals(AndroidPushStatus.Fcm(PeerId("g1")), manager.status.value)
        assertEquals(PROJECT_A, store.stored.fcmConfig)
        assertTrue(unifiedPush.registrations.isEmpty())
    }

    @Test
    fun onFcmTokenRefreshed_newToken_publishesIt_sameToken_publishesNothing() = runTest {
        val fcm = FakeFcmBridge()
        val push = FakePushService(listOf(gateway("g1", fcm = PROJECT_A)))
        val manager = manager(fcm)
        run(manager, push)

        manager.onFcmTokenRefreshed()
        runCurrent()
        assertEquals(1, push.published.size)
        assertEquals(2, fcm.tokenRequests)

        fcm.token = FcmToken.Issued("token-2")
        manager.onFcmTokenRefreshed()
        runCurrent()

        assertEquals(PublishedTarget.Fcm(PeerId("g1"), "token-2"), push.target)
        assertEquals(2, push.published.size)
        assertEquals(listOf(PROJECT_A), fcm.initialized)
    }

    @Test
    fun reconcile_chosenGatewayWithdrawn_switchesToAnotherGatewayOfTheSameProject() = runTest {
        val fcm = FakeFcmBridge()
        val push = FakePushService(listOf(gateway("g1", fcm = PROJECT_A), gateway("g2", fcm = PROJECT_A)))
        val manager = manager(fcm)
        run(manager, push)
        assertEquals(PublishedTarget.Fcm(PeerId("g1"), "token-1"), push.target)

        push.gateways.value = listOf(gateway("g2", fcm = PROJECT_A))
        runCurrent()

        assertEquals(PublishedTarget.Fcm(PeerId("g2"), "token-1"), push.target)
        assertEquals(AndroidPushStatus.Fcm(PeerId("g2")), manager.status.value)
        assertEquals(listOf(PROJECT_A), fcm.initialized)
    }

    @Test
    fun reconcile_committedGateway_isKeptOverANewOne_preferredGateway_isTaken() = runTest {
        val fcm = FakeFcmBridge()
        val push = FakePushService(listOf(gateway("g2", fcm = PROJECT_A)))
        val manager = manager(fcm)
        run(manager, push)

        // g1 sorts first, but the committed target names g2.
        push.gateways.value = listOf(gateway("g1", fcm = PROJECT_A), gateway("g2", fcm = PROJECT_A))
        runCurrent()
        assertEquals(PublishedTarget.Fcm(PeerId("g2"), "token-1"), push.target)

        prefs.value = PushPrefs(preferredGatewayId = "g1")
        runCurrent()

        assertEquals(PublishedTarget.Fcm(PeerId("g1"), "token-1"), push.target)
    }

    @Test
    fun reconcile_gatewayOfAnotherProject_savesItAndAsksForARestart_targetUnchanged() = runTest {
        val fcm = FakeFcmBridge()
        val push = FakePushService(listOf(gateway("g1", fcm = PROJECT_A)))
        val manager = manager(fcm)
        run(manager, push)

        push.gateways.value = listOf(gateway("g2", fcm = PROJECT_B))
        runCurrent()

        assertEquals(AndroidPushStatus.RestartRequired(PeerId("g2")), manager.status.value)
        assertEquals(PROJECT_B, store.stored.fcmConfig)
        assertEquals(listOf(PROJECT_A), fcm.initialized)
        assertEquals(PublishedTarget.Fcm(PeerId("g1"), "token-1"), push.target)
    }

    @Test
    fun restartPending_gatewayOfAnotherProject_isTrue_andStaysSoAfterTheNodeStops() = runTest {
        val fcm = FakeFcmBridge()
        val push = FakePushService(listOf(gateway("g1", fcm = PROJECT_A)))
        val manager = manager(fcm)
        val node = run(manager, push)
        assertFalse(manager.restartPending)

        push.gateways.value = listOf(gateway("g2", fcm = PROJECT_B))
        runCurrent()
        assertTrue(manager.restartPending)

        // The node stops; RestartRequired is a running node's status, the pending restart outlives it.
        node.cancel()
        runCurrent()
        assertTrue(manager.restartPending)
    }

    @Test
    fun restartPending_backToTheProjectRunning_isFalse() = runTest {
        val fcm = FakeFcmBridge()
        val push = FakePushService(listOf(gateway("g1", fcm = PROJECT_A)))
        val manager = manager(fcm)
        run(manager, push)
        push.gateways.value = listOf(gateway("g2", fcm = PROJECT_B))
        runCurrent()

        push.gateways.value = listOf(gateway("g1", fcm = PROJECT_A), gateway("g2", fcm = PROJECT_B))
        runCurrent()

        assertFalse(manager.restartPending)
        assertEquals(AndroidPushStatus.Fcm(PeerId("g1")), manager.status.value)
    }

    @Test
    fun initOnColdStart_savedProject_initializesFirebase_thenRegistersWithoutRestart() = runTest {
        store.stored = PushRegistration(fcmConfig = PROJECT_B)
        val fcm = FakeFcmBridge(token = FcmToken.Issued("token-b"))
        val manager = manager(fcm)

        manager.initOnColdStart()
        assertEquals(listOf(PROJECT_B), fcm.initialized)

        val push = FakePushService(listOf(gateway("g1", fcm = PROJECT_A), gateway("g2", fcm = PROJECT_B)))
        run(manager, push)

        // The gateway of the project already running wins over the first one: no restart.
        assertEquals(PublishedTarget.Fcm(PeerId("g2"), "token-b"), push.target)
        assertEquals(listOf(PROJECT_B), fcm.initialized)
    }

    @Test
    fun initOnColdStart_fossBuild_leavesFcmAlone_andTheSavedProjectIsDropped() = runTest {
        // A project saved by a play build that the foss build was installed over.
        store.stored = PushRegistration(fcmConfig = PROJECT_A)
        val manager = manager(fcm = null)

        manager.initOnColdStart()
        run(manager, FakePushService(listOf(gateway("g1", fcm = PROJECT_A))))

        assertNull(store.stored.fcmConfig)
        assertEquals(listOf<Pair<String, String?>>(NTFY to null), unifiedPush.registrations)
    }

    @Test
    fun reconcile_lastFcmGatewayWithdrawn_autoFallsBackToUnifiedPush_andDeletesToken() = runTest {
        val fcm = FakeFcmBridge()
        val push = FakePushService(listOf(gateway("g1", fcm = PROJECT_A)))
        val manager = manager(fcm)
        run(manager, push)

        push.gateways.value = emptyList()
        runCurrent()

        assertEquals(1, fcm.deletes)
        assertNull(store.stored.fcmConfig)
        assertEquals(listOf<Pair<String, String?>>(NTFY to null), unifiedPush.registrations)
        assertEquals(AndroidPushStatus.WaitingForDistributor(NTFY), manager.status.value)

        manager.onUnifiedPushEndpoint(endpoint("https://ntfy.sh/upA"))
        runCurrent()

        assertEquals(PublishedTarget.UnifiedPush("https://ntfy.sh/upA", null), push.target)
        assertEquals(AndroidPushStatus.UnifiedPush(NTFY, null), manager.status.value)
    }

    @Test
    fun reconcile_fcmTokenFails_keepsUnifiedPushRegistered() = runTest {
        val fcm = FakeFcmBridge(token = FcmToken.Failed)
        val push = FakePushService()
        val manager = manager(fcm)
        run(manager, push)
        manager.onUnifiedPushEndpoint(endpoint("https://ntfy.sh/upA"))
        runCurrent()

        push.gateways.value = listOf(gateway("g1", fcm = PROJECT_A))
        runCurrent()

        assertEquals(AndroidPushStatus.Failed, manager.status.value)
        assertEquals(0, unifiedPush.unregisters)
        assertEquals(PublishedTarget.UnifiedPush("https://ntfy.sh/upA", null), push.target)
    }

    @Test
    fun reconcile_fcmChosen_withoutGateway_clearsTargetAndSaysSo() = runTest {
        prefs.value = PushPrefs(provider = PushProviderChoice.FCM)
        val fcm = FakeFcmBridge()
        val push = FakePushService(listOf(gateway("g1", fcm = PROJECT_A)))
        val manager = manager(fcm)
        run(manager, push)

        push.gateways.value = emptyList()
        runCurrent()

        assertEquals(PublishedTarget.None, push.target)
        assertEquals(AndroidPushStatus.Unavailable(PushUnavailable.NO_FCM_GATEWAY), manager.status.value)
        assertTrue(unifiedPush.registrations.isEmpty())
    }

    @Test
    fun reconcile_noPlayServices_autoTakesUnifiedPush_withoutInitializingFirebase() = runTest {
        val fcm = FakeFcmBridge(available = false)
        val push = FakePushService(listOf(gateway("g1", fcm = PROJECT_A)))
        val manager = manager(fcm)

        run(manager, push)

        assertTrue(fcm.initialized.isEmpty())
        assertEquals(listOf<Pair<String, String?>>(NTFY to null), unifiedPush.registrations)
    }

    @Test
    fun reconcile_fossBuild_takesUnifiedPush_andRefusesAnFcmChoice() = runTest {
        val push = FakePushService(listOf(gateway("g1", fcm = PROJECT_A)))
        val manager = manager(fcm = null)
        run(manager, push)
        manager.onUnifiedPushEndpoint(endpoint("https://ntfy.sh/upA"))
        runCurrent()
        assertEquals(AndroidPushStatus.UnifiedPush(NTFY, null), manager.status.value)

        prefs.value = PushPrefs(provider = PushProviderChoice.FCM)
        runCurrent()

        assertEquals(AndroidPushStatus.Unavailable(PushUnavailable.NO_PLAY_SERVICES), manager.status.value)
        assertEquals(PublishedTarget.None, push.target)
        assertEquals(1, unifiedPush.unregisters)
        assertTrue(push.published.none { it is PublishedTarget.Fcm })
    }

    @Test
    fun onUnifiedPushFailed_vapidRequired_registersOnceMoreThroughAGatewayVapidKey() = runTest {
        val push = FakePushService(listOf(gateway("g1", vapid = VAPID_KEY)))
        val manager = manager(fcm = null)
        run(manager, push)
        assertEquals(listOf<Pair<String, String?>>(NTFY to null), unifiedPush.registrations)

        manager.onUnifiedPushFailed(FailedReason.VAPID_REQUIRED)
        runCurrent()
        assertEquals(listOf(NTFY to null, NTFY to VAPID_KEY), unifiedPush.registrations)

        manager.onUnifiedPushEndpoint(endpoint("https://push.example/wpush/v2/x"))
        runCurrent()
        assertEquals(PublishedTarget.UnifiedPush("https://push.example/wpush/v2/x", PeerId("g1")), push.target)
        assertEquals(AndroidPushStatus.UnifiedPush(NTFY, PeerId("g1")), manager.status.value)

        // Refused even with the key: no third try.
        manager.onUnifiedPushFailed(FailedReason.VAPID_REQUIRED)
        runCurrent()
        assertEquals(2, unifiedPush.registrations.size)
        assertEquals(
            AndroidPushStatus.DistributorRefused(NTFY, FailedReason.VAPID_REQUIRED),
            manager.status.value,
        )
    }

    @Test
    fun onUnifiedPushFailed_vapidRequired_withoutVapidGateway_waitsForOne() = runTest {
        val push = FakePushService()
        val manager = manager(fcm = null)
        run(manager, push)

        manager.onUnifiedPushFailed(FailedReason.VAPID_REQUIRED)
        runCurrent()
        assertEquals(1, unifiedPush.registrations.size)
        assertEquals(
            AndroidPushStatus.DistributorRefused(NTFY, FailedReason.VAPID_REQUIRED),
            manager.status.value,
        )

        push.gateways.value = listOf(gateway("g1", vapid = VAPID_KEY))
        runCurrent()

        assertEquals(NTFY to VAPID_KEY, unifiedPush.registrations.last())
    }

    @Test
    fun reconcile_vapidGatewayWithdrawn_registersAgainWithoutVapid() = runTest {
        prefs.value = PushPrefs(preferredGatewayId = "g1")
        val push = FakePushService(listOf(gateway("g1", vapid = VAPID_KEY)))
        val manager = manager(fcm = null)
        run(manager, push)
        assertEquals(listOf<Pair<String, String?>>(NTFY to VAPID_KEY), unifiedPush.registrations)
        manager.onUnifiedPushEndpoint(endpoint("https://push.example/wpush/v2/x"))
        runCurrent()

        push.gateways.value = emptyList()
        runCurrent()

        assertEquals(NTFY to null, unifiedPush.registrations.last())
        // The endpoint of the old registration is not published again under the new one.
        assertEquals(AndroidPushStatus.WaitingForDistributor(NTFY), manager.status.value)
        assertNull(store.stored.unifiedPush?.endpoint)
    }

    @Test
    fun onUnifiedPushUnregistered_byInstalledDistributor_clearsTarget_andDoesNotRegisterAgain() = runTest {
        val push = FakePushService()
        val manager = manager(fcm = null)
        run(manager, push)
        manager.onUnifiedPushEndpoint(endpoint("https://ntfy.sh/upA"))
        runCurrent()

        manager.onUnifiedPushUnregistered()
        runCurrent()

        assertEquals(PublishedTarget.None, push.target)
        assertEquals(AndroidPushStatus.Unavailable(PushUnavailable.NO_DISTRIBUTOR), manager.status.value)
        assertEquals(1, unifiedPush.registrations.size)
        assertEquals(NTFY, store.stored.declinedDistributor)
    }

    @Test
    fun onUnifiedPushUnregistered_uninstalledDistributor_takesTheNextOne() = runTest {
        unifiedPush.installed = listOf(NTFY, SUNUP)
        prefs.value = PushPrefs(unifiedPushDistributor = NTFY)
        val push = FakePushService()
        val manager = manager(fcm = null)
        run(manager, push)

        unifiedPush.installed = listOf(SUNUP)
        unifiedPush.default = SUNUP
        manager.onUnifiedPushUnregistered()
        runCurrent()

        assertNull(store.stored.declinedDistributor)
        assertEquals(SUNUP to null, unifiedPush.registrations.last())
    }

    @Test
    fun reconcile_severalDistributorsAndNonePicked_saysNoDistributor() = runTest {
        unifiedPush.installed = listOf(NTFY, SUNUP)
        unifiedPush.default = null
        val manager = manager(fcm = null)

        run(manager, FakePushService())

        assertTrue(unifiedPush.registrations.isEmpty())
        assertEquals(AndroidPushStatus.Unavailable(PushUnavailable.NO_DISTRIBUTOR), manager.status.value)
    }

    @Test
    fun reconcileWhileRunning_unansweredRegistration_isSentAgainOncePerRun() = runTest {
        val manager = manager(fcm = null)
        val push = FakePushService()
        val first = run(manager, push)
        prefs.value = PushPrefs(unifiedPushDistributor = NTFY)
        runCurrent()
        assertEquals(1, unifiedPush.registrations.size)
        first.cancel()

        run(manager, push)
        prefs.value = PushPrefs()
        runCurrent()

        assertEquals(listOf<Pair<String, String?>>(NTFY to null, NTFY to null), unifiedPush.registrations)
    }

    @Test
    fun reconcileWhileRunning_answeredRegistration_isNotSentAgain_andItsEndpointIsPublished() = runTest {
        store.stored = PushRegistration(
            unifiedPush = UnifiedPushRegistration(NTFY, null, endpoint("https://ntfy.sh/upA")),
        )
        val push = FakePushService()

        run(manager(fcm = null), push)

        assertTrue(unifiedPush.registrations.isEmpty())
        assertEquals(PublishedTarget.UnifiedPush("https://ntfy.sh/upA", null), push.target)
    }

    @Test
    fun reconcile_off_withdrawsTokenAndTarget() = runTest {
        val fcm = FakeFcmBridge()
        val push = FakePushService(listOf(gateway("g1", fcm = PROJECT_A)))
        val manager = manager(fcm)
        run(manager, push)

        prefs.value = PushPrefs(provider = PushProviderChoice.OFF)
        runCurrent()

        assertEquals(1, fcm.deletes)
        assertNull(store.stored.fcmConfig)
        assertEquals(PublishedTarget.None, push.target)
        assertEquals(AndroidPushStatus.Off, manager.status.value)
    }

    @Test
    fun reconcile_unifiedPushChosen_withdrawsFcm() = runTest {
        val fcm = FakeFcmBridge()
        val push = FakePushService(listOf(gateway("g1", fcm = PROJECT_A)))
        val manager = manager(fcm)
        run(manager, push)

        prefs.value = PushPrefs(provider = PushProviderChoice.UNIFIED_PUSH)
        runCurrent()
        manager.onUnifiedPushEndpoint(endpoint("https://ntfy.sh/upA"))
        runCurrent()

        assertEquals(1, fcm.deletes)
        assertEquals(PublishedTarget.UnifiedPush("https://ntfy.sh/upA", null), push.target)
    }

    @Test
    fun reconcile_publishRefused_reportsTheRefusal() = runTest {
        val fcm = FakeFcmBridge()
        val push = FakePushService(listOf(gateway("g1", fcm = PROJECT_A)))
        push.refusal = GlobalEventRefusal.NotReady
        val manager = manager(fcm)

        run(manager, push)

        assertEquals(AndroidPushStatus.PublishRefused(GlobalEventRefusal.NotReady), manager.status.value)
    }

    @Test
    fun onDistributorPicked_declinedDistributor_registersWithItAgain() = runTest {
        val manager = manager(fcm = null)
        run(manager, FakePushService())
        manager.onUnifiedPushUnregistered()
        runCurrent()
        assertEquals(NTFY, store.stored.declinedDistributor)

        manager.onDistributorPicked(NTFY)
        prefs.value = PushPrefs(unifiedPushDistributor = NTFY)
        runCurrent()

        assertNull(store.stored.declinedDistributor)
        assertEquals(listOf<Pair<String, String?>>(NTFY to null, NTFY to null), unifiedPush.registrations)
        assertEquals(AndroidPushStatus.WaitingForDistributor(NTFY), manager.status.value)
    }

    @Test
    fun recheck_distributorInstalledMeanwhile_registersWithIt() = runTest {
        unifiedPush.installed = emptyList()
        unifiedPush.default = null
        val manager = manager(fcm = null)
        run(manager, FakePushService())
        assertEquals(AndroidPushStatus.Unavailable(PushUnavailable.NO_DISTRIBUTOR), manager.status.value)

        unifiedPush.installed = listOf(NTFY)
        unifiedPush.default = NTFY
        manager.recheck()
        runCurrent()

        assertEquals(listOf<Pair<String, String?>>(NTFY to null), unifiedPush.registrations)
        assertEquals(AndroidPushStatus.WaitingForDistributor(NTFY), manager.status.value)
    }
}
