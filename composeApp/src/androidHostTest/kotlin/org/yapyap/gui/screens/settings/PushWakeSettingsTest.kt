package org.yapyap.gui.screens.settings

import org.unifiedpush.android.connector.FailedReason
import org.yapyap.AndroidPushStatus
import org.yapyap.NTFY
import org.yapyap.PROJECT_A
import org.yapyap.PushUnavailable
import org.yapyap.SUNUP
import org.yapyap.VAPID_KEY
import org.yapyap.gateway
import org.yapyap.gui.prefs.PushPrefs
import org.yapyap.gui.prefs.PushProviderChoice
import org.yapyap.orchestrator.runtime.push.PushGatewayView
import org.yapyap.protocol.PeerId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PushWakeSettingsTest {
    private val fcmOnly = gateway("fcm-only", fcm = PROJECT_A)
    private val vapidOnly = gateway("vapid-only", vapid = VAPID_KEY)
    private val both = gateway("both", fcm = PROJECT_A, vapid = VAPID_KEY)
    private val ntfy = UnifiedPushApp(NTFY, "ntfy")
    private val sunup = UnifiedPushApp(SUNUP, "Sunup")

    private fun settings(
        prefs: PushPrefs = PushPrefs(),
        status: AndroidPushStatus = AndroidPushStatus.NotRunning,
        gateways: List<PushGatewayView> = listOf(fcmOnly, vapidOnly, both),
        installed: List<UnifiedPushApp> = listOf(ntfy),
        hasFcm: Boolean = true,
        batteryExempt: Boolean = false,
    ) = PushWakeSettings.of(prefs, status, gateways, installed, hasFcm, batteryExempt)

    @Test
    fun of_playBuild_offersTheThreeMethods() {
        assertEquals(
            listOf(PushProviderChoice.AUTO, PushProviderChoice.FCM, PushProviderChoice.UNIFIED_PUSH),
            settings().methods,
        )
    }

    @Test
    fun of_fossBuild_offersNoMethod_unlessAnFcmChoiceMustBeUndone() {
        assertTrue(settings(hasFcm = false).methods.isEmpty())
        assertTrue(settings(PushPrefs(provider = PushProviderChoice.UNIFIED_PUSH), hasFcm = false).methods.isEmpty())
        assertEquals(3, settings(PushPrefs(provider = PushProviderChoice.FCM), hasFcm = false).methods.size)
    }

    @Test
    fun of_fcmInUse_listsTheFcmGateways_marksTheOneInUse_andHidesUnifiedPush() {
        val shown = settings(status = AndroidPushStatus.Fcm(both.deviceId))

        assertEquals(listOf(fcmOnly, both), shown.gateways?.map { it.gateway })
        assertEquals(listOf(false, true), shown.gateways?.map { it.inUse })
        assertTrue(shown.automaticGateway)
        assertNull(shown.distributors)
        assertFalse(shown.batteryAdvised)
    }

    @Test
    fun of_autoFallenToUnifiedPush_listsTheVapidGatewaysAndTheDistributors() {
        val shown = settings(status = AndroidPushStatus.UnifiedPush(NTFY, vapidOnly.deviceId))

        assertEquals(listOf(vapidOnly, both), shown.gateways?.map { it.gateway })
        assertEquals(listOf(true, false), shown.gateways?.map { it.inUse })
        assertEquals(listOf(DistributorChoice(ntfy, picked = false, inUse = true)), shown.distributors)
        assertTrue(shown.automaticDistributor)
        assertTrue(shown.batteryAdvised)
    }

    @Test
    fun of_autoInTheFossBuild_isUnifiedPush() {
        val shown = settings(hasFcm = false)

        assertEquals(listOf(vapidOnly, both), shown.gateways?.map { it.gateway })
        assertEquals(listOf(ntfy), shown.distributors?.map { it.app })
    }

    @Test
    fun of_autoWithNoDistributor_showsTheEmptyDistributorList() {
        val shown = settings(
            status = AndroidPushStatus.Unavailable(PushUnavailable.NO_DISTRIBUTOR),
            installed = emptyList(),
        )

        assertEquals(emptyList(), shown.distributors)
    }

    @Test
    fun of_unifiedPushWithoutAVapidGateway_showsNoGatewayList() {
        val shown = settings(PushPrefs(provider = PushProviderChoice.UNIFIED_PUSH), gateways = listOf(fcmOnly))

        assertNull(shown.gateways)
        assertEquals(listOf(ntfy), shown.distributors?.map { it.app })
    }

    @Test
    fun of_fcmWithoutAGateway_showsTheEmptyGatewayList() {
        val shown = settings(
            PushPrefs(provider = PushProviderChoice.FCM),
            status = AndroidPushStatus.Unavailable(PushUnavailable.NO_FCM_GATEWAY),
            gateways = listOf(vapidOnly),
        )

        assertEquals(emptyList(), shown.gateways)
        assertNull(shown.distributors)
    }

    @Test
    fun of_pickedGateway_isPicked_andAWithdrawnPickIsAutomatic() {
        val picked = settings(PushPrefs(preferredGatewayId = both.deviceId.id))
        assertEquals(listOf(false, true), picked.gateways?.map { it.picked })
        assertFalse(picked.automaticGateway)

        val withdrawn = settings(PushPrefs(preferredGatewayId = "gone"))
        assertTrue(withdrawn.automaticGateway)
    }

    @Test
    fun of_pickedDistributor_isPicked_andOneUninstalledIsAutomatic() {
        val unifiedPush = PushProviderChoice.UNIFIED_PUSH
        val picked = settings(
            PushPrefs(provider = unifiedPush, unifiedPushDistributor = SUNUP),
            status = AndroidPushStatus.DistributorRefused(SUNUP, FailedReason.VAPID_REQUIRED),
            installed = listOf(ntfy, sunup),
        )
        assertEquals(
            listOf(DistributorChoice(ntfy, picked = false, inUse = false), DistributorChoice(sunup, true, inUse = true)),
            picked.distributors,
        )
        assertFalse(picked.automaticDistributor)

        val uninstalled = settings(PushPrefs(provider = unifiedPush, unifiedPushDistributor = SUNUP))
        assertTrue(uninstalled.automaticDistributor)
    }

    @Test
    fun of_batteryExempt_advisesNothing() {
        assertFalse(settings(PushPrefs(provider = PushProviderChoice.UNIFIED_PUSH), batteryExempt = true).batteryAdvised)
    }

    @Test
    fun of_restartRequired_marksNoGatewayInUse() {
        val shown = settings(status = AndroidPushStatus.RestartRequired(PeerId("both")))

        assertTrue(shown.gateways.orEmpty().none { it.inUse })
    }

    @Test
    fun of_off_showsNeitherList() {
        val shown = settings(PushPrefs(provider = PushProviderChoice.OFF), status = AndroidPushStatus.Off)

        assertNull(shown.gateways)
        assertNull(shown.distributors)
        assertFalse(shown.batteryAdvised)
    }
}
