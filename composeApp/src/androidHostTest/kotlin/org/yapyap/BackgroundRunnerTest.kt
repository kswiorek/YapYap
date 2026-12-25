package org.yapyap

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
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
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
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
    private val times = IdleTimes(idle = 30.seconds, giveUp = 3.minutes)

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
        times = times,
        timeSource = testScheduler.timeSource,
    ).also {
        it.start()
        runCurrent()
    }

    private fun mode(mode: BackgroundMode) {
        prefs.value = prefs.value.copy(notifications = prefs.value.notifications.copy(background = mode))
    }

    /** WorkManager starting the wake job the runner asked for. */
    private fun TestScope.wakeJob(runner: BackgroundRunner) = backgroundScope.launch { runner.wakeRun() }.also { runCurrent() }

    private fun link() {
        node.activity.value = node.activity.value.copy(linked = true)
    }

    private fun packet(atSecond: Long) {
        node.activity.value = node.activity.value.copy(lastPacketAt = Instant.fromEpochSeconds(atSecond))
    }

    private fun TestScope.assertStopsIn(left: Duration) {
        advanceTimeBy(left - 1.milliseconds)
        assertTrue(node.running)
        advanceTimeBy(2.milliseconds)
        assertFalse(node.running)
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
    fun onPushWake_offScreen_asksForAJob_whichRunsTheNodeUntilIdle_underTheService() = runTest {
        val runner = runner()

        assertEquals(PushWakeHandling.SCHEDULED, runner.onPushWake())
        assertEquals(1, platform.wakes)
        assertFalse(node.running)
        assertTrue(platform.serviceRunning, "while the push still allows the start")
        assertTrue(runner.serviceWanted())
        assertFalse(runner.serviceSticky())

        wakeJob(runner)
        assertTrue(node.running)
        advanceTimeBy(20.seconds)
        link()
        runCurrent()
        assertTrue(platform.serviceRunning)
        assertStopsIn(times.idle)
        assertFalse(platform.serviceRunning)
        assertFalse(runner.serviceWanted())
    }

    @Test
    fun wakeRun_messagesIn_endsTheService_andGoesOnUntilIdle() = runTest {
        val runner = runner()
        runner.onPushWake()
        wakeJob(runner)
        link()
        advanceTimeBy(5.seconds)
        assertTrue(platform.serviceRunning, "connected, but nothing came yet")

        packet(atSecond = 100)
        advanceTimeBy(times.settle - 1.milliseconds)
        packet(atSecond = 101)
        advanceTimeBy(times.settle - 1.milliseconds)
        assertTrue(platform.serviceRunning, "more keeps coming")
        advanceTimeBy(2.milliseconds)
        assertFalse(platform.serviceRunning)
        assertFalse(runner.serviceWanted())

        assertStopsIn(times.idle - times.settle - 1.milliseconds)
    }

    @Test
    fun wakeRun_messageInWhileASyncOrACallWaits_keepsTheService() = runTest {
        val runner = runner()
        wakeJob(runner)
        link()
        ringing.value = RingingCall(room, "General", "Alice")
        packet(atSecond = 100)
        node.activity.value = node.activity.value.copy(syncing = true)
        advanceTimeBy(20.seconds)
        assertTrue(platform.serviceRunning)
        ringing.value = null
        advanceTimeBy(20.seconds)
        assertTrue(platform.serviceRunning, "a missing message is still asked for")

        node.activity.value = node.activity.value.copy(syncing = false)
        advanceTimeBy(times.settle + 1.milliseconds)
        assertFalse(platform.serviceRunning)
    }

    @Test
    fun onPushWake_afterItsServiceEnded_startsItAgainUntilTheNextMessage() = runTest {
        val runner = runner()
        wakeJob(runner)
        link()
        runCurrent()
        packet(atSecond = 100)
        advanceTimeBy(times.settle + 1.milliseconds)
        assertFalse(platform.serviceRunning)

        assertEquals(PushWakeHandling.EXTENDED, runner.onPushWake())
        advanceTimeBy(10.seconds)
        assertTrue(platform.serviceRunning, "the message from before is not what this push announced")

        packet(atSecond = 200)
        advanceTimeBy(times.settle + 1.milliseconds)
        assertFalse(platform.serviceRunning)
    }

    @Test
    fun onPushWake_whoseWorkerStaysAway_stopsTheService_whichTheLateWorkerStartsAgain() = runTest {
        val runner = runner()
        runner.onPushWake()
        advanceTimeBy(times.giveUp - 1.seconds)
        runner.onPushWake()
        advanceTimeBy(times.giveUp - 1.seconds)
        assertTrue(platform.serviceRunning, "counts from the last wake")
        advanceTimeBy(2.seconds)
        assertFalse(platform.serviceRunning)

        wakeJob(runner)
        assertTrue(platform.serviceRunning)
    }

    @Test
    fun onPushWake_whileTheNodeStops_keepsTheServiceForTheNextJob() = runTest {
        val runner = runner()
        wakeJob(runner)
        val stopping = CompletableDeferred<Unit>()
        node.stopGate = stopping
        advanceTimeBy(times.giveUp + 1.milliseconds)
        assertTrue(platform.serviceRunning, "until the node has stopped")
        runner.onPushWake()
        stopping.complete(Unit)
        runCurrent()

        assertTrue(platform.serviceRunning)
    }

    @Test
    fun wakeRun_switchedToAlwaysOn_leavesTheServiceRunning() = runTest {
        val runner = runner()
        wakeJob(runner)
        mode(BackgroundMode.ALWAYS_ON)
        advanceTimeBy(times.giveUp + 1.milliseconds)

        assertTrue(platform.serviceRunning)
    }

    @Test
    fun onPushWake_tellsTheSession_andSoDoesItsJobInANewProcess() = runTest {
        val runner = runner()
        runner.onPushWake()
        assertTrue(node.wokenByPush)
        node.setWokenByPush(false)
        wakeJob(runner)
        assertTrue(node.wokenByPush)
    }

    @Test
    fun onPushWake_whileTheNodeStops_isStillNewsToTheNextRun() = runTest {
        val runner = runner()
        wakeJob(runner)
        node.stopGate = CompletableDeferred()
        advanceTimeBy(times.giveUp + 1.milliseconds)
        runner.onPushWake()
        node.stopGate?.complete(Unit)
        runCurrent()
        wakeJob(runner)
        assertTrue(node.running)
        assertTrue(node.wokenByPush)
    }

    @Test
    fun onPushWake_onScreenWithTheNodeRunning_isNoNewsToTheSession() = runTest {
        focused.value = true
        val runner = runner()
        runner.onPushWake()
        assertFalse(node.wokenByPush)
    }

    @Test
    fun onPushWake_alwaysOn_isNewsUntilTheNodeIsIdleAgain() = runTest {
        mode(BackgroundMode.ALWAYS_ON)
        val runner = runner()
        runner.onPushWake()
        runCurrent()
        assertTrue(node.wokenByPush)
        advanceTimeBy(times.giveUp + 1.milliseconds)
        assertFalse(node.wokenByPush)
        assertTrue(node.running)
    }

    @Test
    fun onPushWake_whileAJobIsQueued_asksForItAgain() = runTest {
        val runner = runner()

        assertEquals(PushWakeHandling.SCHEDULED, runner.onPushWake())
        assertEquals(PushWakeHandling.SCHEDULED, runner.onPushWake())

        assertEquals(2, platform.wakes)
    }

    @Test
    fun onPushWake_whileTheJobRuns_startsItsTimerAgain_withOneBoot() = runTest {
        val runner = runner()
        runner.onPushWake()
        wakeJob(runner)
        link()
        advanceTimeBy(20.seconds)

        assertEquals(PushWakeHandling.EXTENDED, runner.onPushWake())
        runCurrent()

        assertStopsIn(times.idle)
        assertEquals(1, node.boots)
        assertEquals(1, platform.wakes)
    }

    @Test
    fun onPushWake_afterTheJobEnded_asksForAnother() = runTest {
        val runner = runner()
        runner.onPushWake()
        wakeJob(runner)
        advanceTimeBy(times.giveUp + 1.milliseconds)

        assertEquals(PushWakeHandling.SCHEDULED, runner.onPushWake())
        wakeJob(runner)

        assertEquals(2, node.boots)
        assertTrue(node.running)
    }

    @Test
    fun wakeRun_cancelled_stopsTheNode_andTheNextWakeAsksForAJob() = runTest {
        val runner = runner()
        runner.onPushWake()
        val job = wakeJob(runner)

        job.cancel()
        runCurrent()

        assertFalse(node.running)
        assertFalse(platform.serviceRunning)
        assertEquals(PushWakeHandling.SCHEDULED, runner.onPushWake())
    }

    @Test
    fun wakeRun_message_startsTheTimerAgain_butTheEndOfALinkDoesNot() = runTest {
        val runner = runner()
        wakeJob(runner)
        link()
        advanceTimeBy(20.seconds)
        packet(atSecond = 1)
        runCurrent()
        advanceTimeBy(20.seconds)
        node.activity.value = node.activity.value.copy(linked = false)
        runCurrent()

        assertStopsIn(times.idle - 20.seconds)
    }

    @Test
    fun wakeRun_noLink_givesUp() = runTest {
        val runner = runner()
        wakeJob(runner)

        assertStopsIn(times.giveUp)
    }

    @Test
    fun wakeRun_waitingSync_holdsPastTheIdleTime_andLeavesTimeForItsAnswer() = runTest {
        val runner = runner()
        wakeJob(runner)
        link()
        node.activity.value = node.activity.value.copy(syncing = true)
        advanceTimeBy(60.seconds)
        assertTrue(node.running)

        node.activity.value = node.activity.value.copy(syncing = false)
        runCurrent()
        assertStopsIn(times.idle)
    }

    @Test
    fun wakeRun_deliveryThatComesAndGoes_givesUpWithoutTraffic() = runTest {
        val runner = runner()
        wakeJob(runner)
        link()
        runCurrent()

        repeat(17) { step ->
            advanceTimeBy(10.seconds)
            node.activity.value = node.activity.value.copy(delivering = step % 2 == 0)
            runCurrent()
        }

        assertStopsIn(times.giveUp - 170.seconds)
    }

    @Test
    fun wakeRun_ringingCall_holdsUntilItStopsRinging() = runTest {
        val runner = runner()
        wakeJob(runner)
        link()
        ringing.value = RingingCall(room, "General", "Alice")

        advanceTimeBy(times.giveUp + 1.minutes)
        assertTrue(node.running)

        ringing.value = null
        runCurrent()
        assertStopsIn(times.idle)
    }

    @Test
    fun onPushWake_duringACall_keepsNodeAndService_untilTheCallEndsAndTheNodeIsIdle() = runTest {
        focused.value = true
        val runner = runner()
        link()
        calls.value = ActiveCall(room, "General")
        runCurrent()
        focused.value = false
        runCurrent()
        runner.onPushWake()
        wakeJob(runner)

        advanceTimeBy(times.giveUp + 1.minutes)
        assertTrue(node.running)
        assertTrue(platform.serviceRunning)

        val lingers = platform.lingers
        calls.value = null
        runCurrent()
        assertFalse(platform.serviceRunning)
        assertEquals(lingers + 1, platform.lingers)
        backgroundScope.launch { runner.linger() }
        runCurrent()
        assertStopsIn(times.idle)
    }

    @Test
    fun onPushWake_onScreenWithTheNodeRunning_isIgnored() = runTest {
        focused.value = true
        val runner = runner()
        assertTrue(node.running)

        assertEquals(PushWakeHandling.IGNORED, runner.onPushWake())
        assertEquals(0, platform.wakes)
    }

    @Test
    fun onPushWake_alwaysOn_onlyStartsTheService() = runTest {
        mode(BackgroundMode.ALWAYS_ON)
        val runner = runner()

        assertEquals(PushWakeHandling.ALWAYS_ON, runner.onPushWake())
        runCurrent()

        assertTrue(platform.serviceRunning)
        assertEquals(0, platform.wakes)
        assertTrue(runner.serviceWanted())
        assertTrue(runner.serviceSticky())
    }

    @Test
    fun wakeRun_restartPending_endsTheProcessOnceTheNodeStops() = runTest {
        restartPending = true
        val runner = runner()
        wakeJob(runner)

        assertStopsIn(times.giveUp)
        assertTrue(platform.processEnded)
    }

    @Test
    fun wakeRun_noRestartPending_keepsTheProcess() = runTest {
        val runner = runner()
        wakeJob(runner)

        assertStopsIn(times.giveUp)
        assertFalse(platform.processEnded)
    }

    @Test
    fun syncRun_stopsTheNodeOnceIdle() = runTest {
        val runner = runner()
        backgroundScope.launch { runner.syncRun() }
        runCurrent()
        link()
        runCurrent()

        assertStopsIn(times.idle)
    }

    @Test
    fun syncRun_appBackOnScreen_keepsTheNode_andTheProcess() = runTest {
        restartPending = true
        val runner = runner()
        backgroundScope.launch { runner.syncRun() }
        runCurrent()
        focused.value = true

        advanceTimeBy(times.giveUp + 1.milliseconds)

        assertTrue(node.running)
        assertFalse(platform.processEnded)
    }

    @Test
    fun linger_periodicModeLeavingTheScreen_stopsTheNodeOnceIdle() = runTest {
        mode(BackgroundMode.PERIODIC)
        focused.value = true
        val runner = runner()
        link()

        focused.value = false
        runCurrent()
        assertEquals(1, platform.lingers)
        backgroundScope.launch { runner.linger() }
        runCurrent()

        assertStopsIn(times.idle)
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

    @Test
    fun onPushWake_whileTheNodeStops_asksForAnotherJob_andKeepsTheProcess() = runTest {
        restartPending = true
        val stopping = CompletableDeferred<Unit>()
        node.stopGate = stopping
        val runner = runner()
        wakeJob(runner)
        advanceTimeBy(times.giveUp + 1.milliseconds)

        assertEquals(PushWakeHandling.SCHEDULED, runner.onPushWake())
        stopping.complete(Unit)
        runCurrent()
        assertFalse(platform.processEnded, "the job asked for still has to run")

        wakeJob(runner)
        assertTrue(node.running)
    }

    @Test
    fun wakeRun_extendedWithoutALink_waitsForOneAgain() = runTest {
        val runner = runner()
        wakeJob(runner)
        link()
        runCurrent()
        node.activity.value = node.activity.value.copy(linked = false)
        advanceTimeBy(10.seconds)

        assertEquals(PushWakeHandling.EXTENDED, runner.onPushWake())
        runCurrent()

        assertStopsIn(times.giveUp)
    }

    @Test
    fun linger_leftAgain_startsItsTimerAgain_andOneStoppingTheNodeIsReplaced() = runTest {
        focused.value = true
        val runner = runner()
        link()
        focused.value = false
        runCurrent()
        backgroundScope.launch { runner.linger() }
        advanceTimeBy(20.seconds)
        focused.value = true
        runCurrent()
        focused.value = false
        runCurrent()
        assertEquals(1, platform.lingers)

        val stopping = CompletableDeferred<Unit>()
        node.stopGate = stopping
        advanceTimeBy(times.idle + 1.milliseconds)
        focused.value = true
        runCurrent()
        focused.value = false
        runCurrent()

        assertEquals(2, platform.lingers)
        stopping.complete(Unit)
    }
}
