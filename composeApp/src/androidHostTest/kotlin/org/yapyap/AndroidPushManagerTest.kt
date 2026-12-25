package org.yapyap

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.unifiedpush.android.connector.FailedReason
import org.yapyap.gui.prefs.PushPrefs
import org.yapyap.gui.prefs.PushProviderChoice
import org.yapyap.gui.screens.settings.FakePushService
import org.yapyap.gui.screens.settings.PublishedTarget
import org.yapyap.orchestrator.runtime.globalevent.GlobalEventRefusal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours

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
        assertEquals(listOf<PublishedTarget>(PublishedTarget.Fcm("project-a", "token-1")), push.published)
        assertEquals(AndroidPushStatus.Fcm("project-a"), manager.status.value)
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

        assertEquals(PublishedTarget.Fcm("project-a", "token-2"), push.target)
        assertEquals(2, push.published.size)
        assertEquals(listOf(PROJECT_A), fcm.initialized)
    }

    @Test
    fun reconcile_oneOfTwoGatewaysOfAProjectWithdrawn_changesNothing() = runTest {
        val fcm = FakeFcmBridge()
        val push = FakePushService(listOf(gateway("g1", fcm = PROJECT_A), gateway("g2", fcm = PROJECT_A)))
        val manager = manager(fcm)
        run(manager, push)

        push.gateways.value = listOf(gateway("g2", fcm = PROJECT_A))
        runCurrent()

        assertEquals(listOf<PublishedTarget>(PublishedTarget.Fcm("project-a", "token-1")), push.published)
        assertEquals(AndroidPushStatus.Fcm("project-a"), manager.status.value)
    }

    @Test
    fun reconcile_nothingRegistered_takesTheProjectWithTheMostGateways_tiesByLowestId() = runTest {
        val most = FakePushService(
            listOf(gateway("g1", PROJECT_A), gateway("g2", PROJECT_B), gateway("g3", PROJECT_B)),
        )
        run(manager(FakeFcmBridge()), most)
        assertEquals(PublishedTarget.Fcm("project-b", "token-1"), most.target)

        store.stored = PushRegistration()
        val tied = FakePushService(listOf(gateway("g1", PROJECT_B), gateway("g2", PROJECT_A)))
        run(manager(FakeFcmBridge()), tied)
        assertEquals(PublishedTarget.Fcm("project-a", "token-1"), tied.target)
    }

    @Test
    fun reconcile_registeredProject_isKeptOverOneWithMoreGateways_pickedProject_isTaken() = runTest {
        val push = FakePushService(listOf(gateway("g1", fcm = PROJECT_A)))
        val manager = manager(FakeFcmBridge())
        run(manager, push)

        push.gateways.value = listOf(gateway("g1", PROJECT_A), gateway("g2", PROJECT_B), gateway("g3", PROJECT_B))
        runCurrent()
        assertEquals(AndroidPushStatus.Fcm("project-a"), manager.status.value)

        prefs.value = PushPrefs(preferredProjectId = "project-b")
        runCurrent()

        assertEquals(AndroidPushStatus.RestartRequired("project-b"), manager.status.value)
        assertTrue(manager.restartPending)
    }

    @Test
    fun reconcile_projectDescribedDifferentlyByAnotherGateway_needsNoRestart() = runTest {
        val push = FakePushService(listOf(gateway("g2", fcm = PROJECT_A)))
        val manager = manager(FakeFcmBridge())
        run(manager, push)

        push.gateways.value = listOf(gateway("g1", PROJECT_A.copy(apiKey = "AIza-other")), gateway("g2", PROJECT_A))
        runCurrent()

        assertEquals(AndroidPushStatus.Fcm("project-a"), manager.status.value)
        assertFalse(manager.restartPending)
    }

    @Test
    fun reconcile_gatewayOfAnotherProject_savesItAndAsksForARestart_targetUnchanged() = runTest {
        val fcm = FakeFcmBridge()
        val push = FakePushService(listOf(gateway("g1", fcm = PROJECT_A)))
        val manager = manager(fcm)
        run(manager, push)

        push.gateways.value = listOf(gateway("g2", fcm = PROJECT_B))
        runCurrent()

        assertEquals(AndroidPushStatus.RestartRequired("project-b"), manager.status.value)
        assertEquals(PROJECT_B, store.stored.fcmConfig)
        assertEquals(listOf(PROJECT_A), fcm.initialized)
        assertEquals(PublishedTarget.Fcm("project-a", "token-1"), push.target)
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
        assertEquals(AndroidPushStatus.Fcm("project-a"), manager.status.value)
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

        // The project already running wins over the lower ID: no restart.
        assertEquals(PublishedTarget.Fcm("project-b", "token-b"), push.target)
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
        assertEquals(listOf(NTFY), unifiedPush.registrations)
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
        assertEquals(listOf(NTFY), unifiedPush.registrations)
        assertEquals(AndroidPushStatus.WaitingForDistributor(NTFY), manager.status.value)

        manager.onUnifiedPushEndpoint(endpoint("https://ntfy.sh/upA"))
        runCurrent()

        assertEquals(PublishedTarget.UnifiedPush("https://ntfy.sh/upA"), push.target)
        assertEquals(AndroidPushStatus.UnifiedPush(NTFY), manager.status.value)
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
        assertEquals(PublishedTarget.UnifiedPush("https://ntfy.sh/upA"), push.target)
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
        assertEquals(listOf(NTFY), unifiedPush.registrations)
    }

    @Test
    fun reconcile_fossBuild_takesUnifiedPush_andRefusesAnFcmChoice() = runTest {
        val push = FakePushService(listOf(gateway("g1", fcm = PROJECT_A)))
        val manager = manager(fcm = null)
        run(manager, push)
        manager.onUnifiedPushEndpoint(endpoint("https://ntfy.sh/upA"))
        runCurrent()
        assertEquals(AndroidPushStatus.UnifiedPush(NTFY), manager.status.value)

        prefs.value = PushPrefs(provider = PushProviderChoice.FCM)
        runCurrent()

        assertEquals(AndroidPushStatus.Unavailable(PushUnavailable.NO_PLAY_SERVICES), manager.status.value)
        assertEquals(PublishedTarget.None, push.target)
        assertEquals(1, unifiedPush.unregisters)
        assertTrue(push.published.none { it is PublishedTarget.Fcm })
    }

    @Test
    fun onUnifiedPushFailed_vapidRequired_saysSo_andIsNotAskedAgain() = runTest {
        val manager = manager(fcm = null)
        val first = run(manager, FakePushService())

        manager.onUnifiedPushFailed(FailedReason.VAPID_REQUIRED)
        runCurrent()
        first.cancel()
        run(manager, FakePushService())

        assertEquals(listOf(NTFY), unifiedPush.registrations)
        assertEquals(
            AndroidPushStatus.DistributorRefused(NTFY, FailedReason.VAPID_REQUIRED),
            manager.status.value,
        )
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
        assertEquals(SUNUP, unifiedPush.registrations.last())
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

        assertEquals(listOf(NTFY, NTFY), unifiedPush.registrations)
    }

    @Test
    fun reconcileWhileRunning_answeredRegistration_isNotSentAgain_andItsEndpointIsPublished() = runTest {
        store.stored = PushRegistration(
            unifiedPush = UnifiedPushRegistration(NTFY, endpoint("https://ntfy.sh/upA")),
        )
        val push = FakePushService()

        run(manager(fcm = null), push)

        assertTrue(unifiedPush.registrations.isEmpty())
        assertEquals(PublishedTarget.UnifiedPush("https://ntfy.sh/upA"), push.target)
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
        assertEquals(PublishedTarget.UnifiedPush("https://ntfy.sh/upA"), push.target)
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
    fun reconcile_registeredPhoneStarts_beforeGatewaysAreRead_keepsTokenAndTarget() = runTest {
        unifiedPush.installed = emptyList()
        unifiedPush.default = null
        store.stored = PushRegistration(fcmConfig = PROJECT_A)
        val fcm = FakeFcmBridge()
        val push = FakePushService(gateways = null)
        push.registerFcmTarget("project-a", "token-1")
        val manager = manager(fcm).also { it.initOnColdStart() }

        run(manager, push)
        push.gateways.value = listOf(gateway("g1", fcm = PROJECT_A))
        runCurrent()

        assertEquals(0, fcm.deletes)
        assertEquals(listOf<PublishedTarget>(PublishedTarget.Fcm("project-a", "token-1")), push.published)
        assertEquals(AndroidPushStatus.Fcm("project-a"), manager.status.value)
    }

    @Test
    fun reconcile_fcmTokenFails_isTriedAgainWhileTheNodeRuns() = runTest {
        val fcm = FakeFcmBridge(token = FcmToken.Failed)
        val push = FakePushService(listOf(gateway("g1", fcm = PROJECT_A)))
        val manager = manager(fcm)
        run(manager, push)
        assertEquals(AndroidPushStatus.Failed, manager.status.value)

        advanceTimeBy(1.hours)
        assertTrue(fcm.tokenRequests in 3..20, "tried ${fcm.tokenRequests} times in an hour")
        fcm.token = FcmToken.Issued("token-1")
        advanceTimeBy(1.hours)

        assertEquals(AndroidPushStatus.Fcm("project-a"), manager.status.value)
        assertEquals(PublishedTarget.Fcm("project-a", "token-1"), push.target)
        val requests = fcm.tokenRequests
        advanceTimeBy(1.hours)
        assertEquals(requests, fcm.tokenRequests, "a registered phone asks no more")
    }

    @Test
    fun reconcile_publishRefusedWhileSyncing_isTriedAgain() = runTest {
        val push = FakePushService(listOf(gateway("g1", fcm = PROJECT_A)))
        push.refusal = GlobalEventRefusal.NotReady
        val manager = manager(FakeFcmBridge())
        run(manager, push)

        push.refusal = null
        advanceTimeBy(1.hours)

        assertEquals(AndroidPushStatus.Fcm("project-a"), manager.status.value)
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
        assertEquals(listOf(NTFY, NTFY), unifiedPush.registrations)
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

        assertEquals(listOf(NTFY), unifiedPush.registrations)
        assertEquals(AndroidPushStatus.WaitingForDistributor(NTFY), manager.status.value)
    }
}
