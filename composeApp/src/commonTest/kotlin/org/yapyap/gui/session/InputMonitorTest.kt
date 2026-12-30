package org.yapyap.gui.session

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.gui.prefs.AwayPrefs
import org.yapyap.gui.state.FakeOrchestratorRuntime
import org.yapyap.orchestrator.DeviceUse

class InputMonitorTest {
    private val monitor = FakeInputMonitor()
    private val prefs = MutableStateFlow(AwayPrefs())

    @Test
    fun desktopUse_noInputForTheSetTime_followsTheSetting() = runTest {
        var use: DeviceUse? = null
        backgroundScope.launch { desktopUse(monitor, prefs).collect { use = it } }
        monitor.idleFor.value = 3.minutes
        runCurrent()
        assertEquals(DeviceUse.IDLE, use)
        prefs.value = AwayPrefs(awayAfterMinutes = 5)
        runCurrent()
        assertEquals(DeviceUse.IN_USE, use)
    }

    @Test
    fun desktopUse_lockedScreen_countsUnlessTurnedOff() = runTest {
        var use: DeviceUse? = null
        backgroundScope.launch { desktopUse(monitor, prefs).collect { use = it } }
        monitor.locked.value = true
        runCurrent()
        assertEquals(DeviceUse.LOCKED, use)
        prefs.value = AwayPrefs(lockCountsAsAway = false)
        runCurrent()
        assertEquals(DeviceUse.IN_USE, use)
    }

    @Test
    fun phoneUse_goesByWhetherTheAppIsOnScreen() = runTest {
        val onScreen = MutableStateFlow(false)
        assertEquals(DeviceUse.BACKGROUND, phoneUse(onScreen).first())
        onScreen.value = true
        assertEquals(DeviceUse.IN_USE, phoneUse(onScreen).first())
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
