package org.yapyap.gui.platform.input

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

class DesktopInputMonitorTest {
    private class Source(private val works: Boolean, private val states: Flow<Boolean>) : IdleSource {
        override suspend fun available() = works
        override fun idle(after: Duration) = states
    }

    /** Short, since the monitor runs on real threads. */
    private val config = InputConfig(pollInterval = 10.milliseconds, retryAfter = 10.milliseconds)

    private fun monitor(sources: List<IdleSource>, fallback: Boolean = false, locked: Flow<Boolean> = emptyFlow()) =
        DesktopInputMonitor(sources, Source(true, flowOf(fallback)), locked, config)

    @Test
    fun idle_takesTheFirstSourceThatWorks() = runTest {
        val monitor = monitor(listOf(Source(false, flowOf(false)), Source(true, flowOf(true))))
        assertEquals(true, monitor.idle(2.minutes).first())
    }

    @Test
    fun idle_sourceFailsWithoutAnAnswer_goesOnWithTheFallback_untilItWorksAgain() = runTest {
        var tries = 0
        val recovering = flow {
            if (++tries < 3) error("gone")
            emit(true)
        }
        assertEquals(listOf(false, true), monitor(listOf(Source(true, recovering))).idle(2.minutes).take(2).toList())
    }

    @Test
    fun idle_sourceFailsOnce_isUsedAgain_andNobodyCountsAsIdleMeanwhile() = runTest {
        var tries = 0
        val interrupted = flow {
            tries++
            emit(false)
            if (tries < 3) error("timed out")
            emit(true)
        }
        val states = monitor(listOf(Source(true, interrupted)), fallback = true).idle(2.minutes).take(2).toList()
        assertEquals(listOf(false, true), states)
        assertEquals(3, tries)
    }

    @Test
    fun idle_controllerInUse_isNotIdle_thoughTheSystemSaysSo() = runTest {
        var looks = 0
        val controllers = { mapOf("js0" to ControllerState(pressed = setOf(looks++), axes = emptyList())) }
        val source = Source(true, flowOf(true))
        val monitor = DesktopInputMonitor(listOf(source), source, emptyFlow(), config, controllers)
        assertEquals(false, monitor.idle(2.minutes).first())
    }

    @Test
    fun locked_theSystemFails_countsAsUnlocked_untilItAnswersAgain() = runTest {
        var tries = 0
        val recovering = flow {
            if (++tries < 3) error("no bus")
            emit(true)
        }
        assertEquals(listOf(false, true), monitor(emptyList(), locked = recovering).locked.take(2).toList())
    }

    @Test
    fun signalledState_signalWhileAsking_isNotOverwrittenByTheOlderAnswer() = runTest {
        lateinit var signal: (Boolean) -> Unit
        var closed = false
        val states = signalledState(
            InputConfig(),
            subscribe = { told ->
                signal = told
                AutoCloseable { closed = true }
            },
            ask = {
                signal(true)
                false
            },
        )
        val seen = mutableListOf<Boolean>()
        val watching = backgroundScope.launch { states.collect { seen += it } }
        runCurrent()
        assertEquals(listOf(true), seen)
        watching.cancelAndJoin()
        assertTrue(closed)
    }

    @Test
    fun signalledState_askingFails_closesTheSubscription() = runTest {
        var closed = false
        val states = signalledState(InputConfig(), subscribe = { AutoCloseable { closed = true } }, ask = { error("timed out") })
        assertFailsWith<IllegalStateException> { states.collect { } }
        assertTrue(closed)
    }

    @Test
    fun polledIdle_isTrueOnceTheTimeHasPassed_andFalseSoonAfterInput() = runTest {
        var lastInput = 0L
        var idle: Boolean? = null
        backgroundScope.launch {
            polledIdle(2.minutes, InputConfig()) { (testScheduler.currentTime - lastInput).milliseconds }.collect { idle = it }
        }
        advanceTimeBy(1.minutes)
        assertEquals(false, idle)
        advanceTimeBy(1.minutes)
        runCurrent()
        assertEquals(true, idle)
        lastInput = testScheduler.currentTime
        advanceTimeBy(InputConfig().pollInterval + 1.milliseconds)
        assertEquals(false, idle)
    }

    @Test
    fun ticksBetween_theCounterWrapped_isStillTheTimeBetween() {
        assertEquals(20.milliseconds, ticksBetween(from = -10, to = 10))
        assertEquals(100.milliseconds, ticksBetween(from = Int.MAX_VALUE, to = Int.MIN_VALUE + 99))
    }
}
