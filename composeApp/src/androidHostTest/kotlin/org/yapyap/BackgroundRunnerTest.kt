package org.yapyap

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.BackgroundRunner.Companion.LINGER
import org.yapyap.BackgroundRunner.Companion.SYNC_WINDOW
import org.yapyap.gui.prefs.BackgroundMode
import org.yapyap.gui.prefs.NotificationPrefs
import org.yapyap.gui.prefs.UiPreferences
import org.yapyap.gui.session.ActiveCall
import org.yapyap.gui.session.RingingCall
import org.yapyap.protocol.RoomId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

@OptIn(ExperimentalCoroutinesApi::class)
class BackgroundRunnerTest {
    private val prefs =
        MutableStateFlow(UiPreferences(notifications = NotificationPrefs(background = BackgroundMode.PUSH)))
    private val focused = MutableStateFlow(false)
    private val calls = MutableStateFlow<ActiveCall?>(null)
    private val ringing = MutableStateFlow<RingingCall?>(null)
    private val node = FakeBackgroundNode()
    private val platform = RecordingBackgroundPlatform()
    private var restartPending = false

    private val room = RoomId(Uuid.parse("12345678-1234-1234-1234-123456789abc"))

    /** A started runner on the test's virtual clock, its mode collector already run. */
    private fun TestScope.runner(): BackgroundRunner = BackgroundRunner(
        scope = backgroundScope,
        prefs = prefs,
        windowFocused = focused,
        calls = calls,
        ringing = ringing,
        node = node,
        platform = platform,
        restartPending = { restartPending },
        timeSource = testScheduler.timeSource,
    ).also {
        it.start()
        runCurrent()
    }

    private fun mode(mode: BackgroundMode) {
        prefs.value = prefs.value.copy(notifications = prefs.value.notifications.copy(background = mode))
    }

    @Test
    fun start_pushMode_schedulesPeriodicSync_andRunsNoService() = runTest {
        val runner = runner()

        assertTrue(platform.periodicSyncScheduled)
        assertFalse(platform.serviceRunning)
        assertFalse(runner.serviceWanted())
        assertFalse(runner.serviceSticky())
    }

    @Test
    fun onPushWake_offScreen_startsServiceAndBootsNode_thenStopsBothAtTheWindowEnd() = runTest {
        val runner = runner()

        assertEquals(PushWakeHandling.SERVICE, runner.onPushWake())
        runCurrent()
        assertTrue(node.running)
        assertTrue(platform.serviceRunning)
        assertTrue(runner.serviceWanted())

        advanceTimeBy(SYNC_WINDOW - 1.milliseconds)
        assertTrue(node.running)
        advanceTimeBy(2.milliseconds)
        assertFalse(node.running)
        assertFalse(platform.serviceRunning)
        assertFalse(runner.serviceWanted())
    }

    @Test
    fun onPushWake_duringTheWindow_movesItsEnd_withOneBootAndOneServiceStart() = runTest {
        val runner = runner()
        runner.onPushWake()
        advanceTimeBy(2.minutes)

        assertEquals(PushWakeHandling.EXTENDED, runner.onPushWake())
        advanceTimeBy(SYNC_WINDOW - 1.milliseconds)
        assertTrue(node.running)
        advanceTimeBy(2.milliseconds)

        assertFalse(node.running)
        assertEquals(1, node.boots)
        assertEquals(1, platform.serviceStarts)
    }

    @Test
    fun onPushWake_afterTheWindowEnded_opensANewOne() = runTest {
        val runner = runner()
        runner.onPushWake()
        advanceTimeBy(SYNC_WINDOW + 1.milliseconds)

        assertEquals(PushWakeHandling.SERVICE, runner.onPushWake())
        runCurrent()

        assertTrue(node.running)
        assertEquals(2, node.boots)
    }

    @Test
    fun onPushWake_onScreenWithTheNodeRunning_isIgnored() = runTest {
        focused.value = true
        val runner = runner()
        assertTrue(node.running)

        assertEquals(PushWakeHandling.IGNORED, runner.onPushWake())
        assertEquals(0, platform.serviceStarts)
    }

    @Test
    fun onPushWake_callAtTheWindowEnd_keepsNodeAndService_untilTheCallEndsAndTheNodeLingers() = runTest {
        val runner = runner()
        runner.onPushWake()
        runCurrent()
        calls.value = ActiveCall(room, "General")
        runCurrent()

        advanceTimeBy(SYNC_WINDOW + 1.minutes)
        assertTrue(node.running)
        assertTrue(platform.serviceRunning)

        calls.value = null
        runCurrent()
        assertFalse(platform.serviceRunning)
        assertEquals(1, platform.lingers)
        // WorkManager runs the linger the runner asked for.
        backgroundScope.launch { runner.linger() }
        advanceTimeBy(LINGER - 1.milliseconds)
        assertTrue(node.running)
        advanceTimeBy(2.milliseconds)
        assertFalse(node.running)
    }

    @Test
    fun onPushWake_callRingingAtTheWindowEnd_holdsUntilItStopsRinging() = runTest {
        val runner = runner()
        runner.onPushWake()
        runCurrent()
        ringing.value = RingingCall(room, "General", "Alice")

        advanceTimeBy(SYNC_WINDOW + 1.minutes)
        assertTrue(node.running)
        assertTrue(platform.serviceRunning)

        ringing.value = null
        runCurrent()
        assertFalse(node.running)
        assertFalse(platform.serviceRunning)
    }

    @Test
    fun onPushWake_serviceRefused_asksForTheWakeWorker_whichHoldsTheWindow() = runTest {
        platform.refuseService = true
        val runner = runner()

        assertEquals(PushWakeHandling.WORKER, runner.onPushWake())
        // A second wake before the worker runs moves the end of the same window.
        assertEquals(PushWakeHandling.EXTENDED, runner.onPushWake())
        assertEquals(1, platform.wakes)
        assertFalse(node.running)

        backgroundScope.launch { runner.wakeWindow() }
        runCurrent()
        assertTrue(node.running)
        advanceTimeBy(SYNC_WINDOW + 1.milliseconds)
        assertFalse(node.running)
        assertEquals(0, platform.serviceStarts)
    }

    @Test
    fun wakeWindow_runAgainInANewProcess_holdsAWholeWindow() = runTest {
        // WorkManager reruns a wake worker the process died in; the new process has seen no wake.
        val runner = runner()

        backgroundScope.launch { runner.wakeWindow() }
        advanceTimeBy(SYNC_WINDOW - 1.milliseconds)
        assertTrue(node.running)
        advanceTimeBy(2.milliseconds)
        assertFalse(node.running)
    }

    @Test
    fun onPushWake_alwaysOn_onlyStartsTheService() = runTest {
        mode(BackgroundMode.ALWAYS_ON)
        val runner = runner()

        assertEquals(PushWakeHandling.ALWAYS_ON, runner.onPushWake())
        runCurrent()

        assertTrue(platform.serviceRunning)
        assertEquals(0, node.boots)
        assertTrue(runner.serviceWanted())
        assertTrue(runner.serviceSticky())
    }

    @Test
    fun onPushWake_restartPending_endsTheProcessOnceTheWindowStopsTheNode() = runTest {
        restartPending = true
        val runner = runner()
        runner.onPushWake()

        advanceTimeBy(SYNC_WINDOW - 1.milliseconds)
        assertFalse(platform.processEnded)
        advanceTimeBy(2.milliseconds)

        assertFalse(node.running)
        assertTrue(platform.processEnded)
    }

    @Test
    fun onPushWake_noRestartPending_keepsTheProcessAfterTheWindow() = runTest {
        val runner = runner()
        runner.onPushWake()
        advanceTimeBy(SYNC_WINDOW + 1.milliseconds)

        assertFalse(node.running)
        assertFalse(platform.processEnded)
    }

    @Test
    fun syncWindow_appBackOnScreen_keepsTheNode_andTheProcess() = runTest {
        restartPending = true
        val runner = runner()
        backgroundScope.launch { runner.syncWindow() }
        runCurrent()
        focused.value = true
        runCurrent()

        advanceTimeBy(SYNC_WINDOW + 1.milliseconds)

        assertTrue(node.running)
        assertFalse(platform.processEnded)
    }

    @Test
    fun linger_periodicModeLeavingTheScreen_stopsTheNodeAfterTheLinger() = runTest {
        mode(BackgroundMode.PERIODIC)
        focused.value = true
        val runner = runner()
        assertTrue(node.running)

        focused.value = false
        runCurrent()
        assertEquals(1, platform.lingers)
        backgroundScope.launch { runner.linger() }
        advanceTimeBy(LINGER - 1.milliseconds)
        assertTrue(node.running)
        advanceTimeBy(2.milliseconds)

        assertFalse(node.running)
        assertFalse(platform.serviceRunning)
    }

    @Test
    fun start_switchToAlwaysOn_cancelsPeriodicSync_andTheServiceFollowsTheNode() = runTest {
        focused.value = true
        val runner = runner()
        assertTrue(node.running)
        assertFalse(platform.serviceRunning)

        mode(BackgroundMode.ALWAYS_ON)
        runCurrent()

        assertFalse(platform.periodicSyncScheduled)
        assertTrue(platform.serviceRunning)
        assertTrue(runner.serviceSticky())
    }
}
