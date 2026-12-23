package org.yapyap.gui.screens.settings

import org.unifiedpush.android.connector.FailedReason
import org.yapyap.AndroidPushStatus
import org.yapyap.NTFY
import org.yapyap.PROJECT_A
import org.yapyap.PROJECT_B
import org.yapyap.PushUnavailable
import org.yapyap.SUNUP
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
    private val a1 = gateway("a1", fcm = PROJECT_A)
    private val a2 = gateway("a2", fcm = PROJECT_A)
    private val b1 = gateway("b1", fcm = PROJECT_B)
    private val ntfy = UnifiedPushApp(NTFY, "ntfy")
    private val sunup = UnifiedPushApp(SUNUP, "Sunup")

    private fun settings(
        prefs: PushPrefs = PushPrefs(),
        status: AndroidPushStatus = AndroidPushStatus.NotRunning,
        gateways: List<PushGatewayView> = listOf(b1, a1, a2),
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
    fun of_fcmInUse_listsTheProjects_marksTheOneInUse_andHidesUnifiedPush() {
        val shown = settings(status = AndroidPushStatus.Fcm("project-a"))

        assertEquals(
            listOf(
                ProjectChoice("project-a", listOf("Owner a1", "Owner a2"), picked = false, inUse = true),
                ProjectChoice("project-b", listOf("Owner b1"), picked = false, inUse = false),
            ),
            shown.projects,
        )
        assertTrue(shown.automaticProject)
        assertNull(shown.distributors)
        assertFalse(shown.batteryAdvised)
    }

    @Test
    fun of_twoDevicesOfOneOwner_nameTheOwnerOnce() {
        val shown = settings(gateways = listOf(a1, a1.copy(deviceId = PeerId("a1-laptop"))))

        assertEquals(listOf("Owner a1"), shown.projects?.single()?.offeredBy)
    }

    @Test
    fun of_autoFallenToUnifiedPush_listsTheDistributorsAndNoProjects() {
        val shown = settings(status = AndroidPushStatus.UnifiedPush(NTFY))

        assertNull(shown.projects)
        assertEquals(listOf(DistributorChoice(ntfy, picked = false, inUse = true)), shown.distributors)
        assertTrue(shown.automaticDistributor)
        assertTrue(shown.batteryAdvised)
    }

    @Test
    fun of_autoInTheFossBuild_isUnifiedPush() {
        val shown = settings(hasFcm = false)

        assertNull(shown.projects)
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
    fun of_fcmWithoutAGateway_showsTheEmptyProjectList() {
        val shown = settings(
            PushPrefs(provider = PushProviderChoice.FCM),
            status = AndroidPushStatus.Unavailable(PushUnavailable.NO_FCM_GATEWAY),
            gateways = emptyList(),
        )

        assertEquals(emptyList(), shown.projects)
        assertNull(shown.distributors)
    }

    @Test
    fun of_pickedProject_isPicked_andAWithdrawnPickIsAutomatic() {
        val picked = settings(PushPrefs(preferredProjectId = "project-b"))
        assertEquals(listOf(false, true), picked.projects?.map { it.picked })
        assertFalse(picked.automaticProject)

        val withdrawn = settings(PushPrefs(preferredProjectId = "gone"))
        assertTrue(withdrawn.automaticProject)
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
    fun of_restartRequired_marksNoProjectInUse() {
        val shown = settings(status = AndroidPushStatus.RestartRequired("project-b"))

        assertTrue(shown.projects.orEmpty().none { it.inUse })
    }

    @Test
    fun of_off_showsNeitherList() {
        val shown = settings(PushPrefs(provider = PushProviderChoice.OFF), status = AndroidPushStatus.Off)

        assertNull(shown.projects)
        assertNull(shown.distributors)
        assertFalse(shown.batteryAdvised)
    }
}
