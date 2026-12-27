package org.yapyap.gui.session

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.gui.prefs.NotificationPrefs
import org.yapyap.gui.screens.settings.FakePushService

@OptIn(ExperimentalCoroutinesApi::class)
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
    fun tellActive_userAwayWhenTheNodeRestarts_isToldAgain() = runTest {
        val away = MutableStateFlow(false)
        val first = FakePushService()
        val running = backgroundScope.launch { tellActive(away, first) }
        runCurrent()
        away.value = true
        runCurrent()
        assertEquals(listOf(true, false), first.activity)
        running.cancel()

        val restarted = FakePushService()
        backgroundScope.launch { tellActive(away, restarted) }
        runCurrent()
        assertEquals(listOf(false), restarted.activity)
    }
}
