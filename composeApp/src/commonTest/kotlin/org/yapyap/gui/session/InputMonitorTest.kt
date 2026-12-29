package org.yapyap.gui.session

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.gui.prefs.NotificationPrefs
import org.yapyap.gui.state.FakeOrchestratorRuntime
import org.yapyap.orchestrator.DeviceUse

class InputMonitorTest {
    private val monitor = FakeInputMonitor()
    private val prefs = MutableStateFlow(NotificationPrefs())

    @Test
    fun away_noInputForTheSetTime_followsTheSetting() = runTest {
        var away: Boolean? = null
        backgroundScope.launch { userAway(monitor, prefs).collect { away = it } }
        monitor.idleFor.value = 3.minutes
        runCurrent()
        assertEquals(true, away)
        prefs.value = NotificationPrefs(awayAfterMinutes = 5)
        runCurrent()
        assertEquals(false, away)
    }

    @Test
    fun away_lockedScreen_countsUnlessTurnedOff() = runTest {
        var away: Boolean? = null
        backgroundScope.launch { userAway(monitor, prefs).collect { away = it } }
        monitor.locked.value = true
        runCurrent()
        assertEquals(true, away)
        prefs.value = NotificationPrefs(lockCountsAsAway = false)
        runCurrent()
        assertEquals(false, away)
    }

    @Test
    fun deviceUse_desktop_goesByTheUserNotTheWindow() = runTest {
        val away = MutableStateFlow(false)
        val onScreen = MutableStateFlow(false)
        assertEquals(DeviceUse.IN_USE, deviceUse(away, onScreen).first())
        away.value = true
        onScreen.value = true
        assertEquals(DeviceUse.IDLE, deviceUse(away, onScreen).first())
    }

    @Test
    fun deviceUse_phone_goesByWhetherTheAppIsOnScreen() = runTest {
        val onScreen = MutableStateFlow(false)
        assertEquals(DeviceUse.BACKGROUND, deviceUse(null, onScreen).first())
        onScreen.value = true
        assertEquals(DeviceUse.IN_USE, deviceUse(null, onScreen).first())
    }

    @Test
    fun reportUse_awayWhenTheNodeRestarts_isReportedAgain() = runTest {
        val use = MutableStateFlow(DeviceUse.IN_USE)
        val first = FakeOrchestratorRuntime()
        val running = backgroundScope.launch { reportUse(use, first) }
        runCurrent()
        use.value = DeviceUse.IDLE
        runCurrent()
        assertEquals(listOf(DeviceUse.IN_USE, DeviceUse.IDLE), first.uses)
        running.cancel()

        val restarted = FakeOrchestratorRuntime()
        backgroundScope.launch { reportUse(use, restarted) }
        runCurrent()
        assertEquals(listOf(DeviceUse.IDLE), restarted.uses)
    }
}
