package org.yapyap.gui.platform.input

import kotlinx.coroutines.ExperimentalCoroutinesApi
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
import kotlin.test.assertFalse
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

@OptIn(ExperimentalCoroutinesApi::class)
class DesktopInputMonitorTest {
    private class Source(private val works: Boolean, private val states: Flow<Boolean>) : IdleSource {
        override suspend fun available() = works
        override fun idle(after: Duration) = states
    }

    @Test
    fun idle_takesTheFirstSourceThatWorks() = runTest {
        val monitor = DesktopInputMonitor(
            listOf(Source(false, flowOf(false)), Source(true, flowOf(true))), Source(true, flowOf(false)), emptyFlow(),
        )
        assertEquals(true, monitor.idle(2.minutes).first())
    }

    @Test
    fun idle_sourceFails_goesOnWithTheFallback() = runTest {
        val failing = flow {
            emit(true)
            error("gone")
        }
        val monitor = DesktopInputMonitor(listOf(Source(true, failing)), Source(true, flowOf(false)), emptyFlow())
        assertEquals(listOf(true, false), monitor.idle(2.minutes).take(2).toList())
    }

    @Test
    fun locked_theSystemFails_countsAsUnlocked() = runTest {
        val monitor = DesktopInputMonitor(emptyList(), Source(true, emptyFlow()), flow { error("no bus") })
        assertFalse(monitor.locked.first())
    }

    @Test
    fun polledIdle_isTrueOnceTheTimeHasPassed_andFalseSoonAfterInput() = runTest {
        var lastInput = 0L
        var idle: Boolean? = null
        backgroundScope.launch {
            polledIdle(2.minutes) { (testScheduler.currentTime - lastInput).milliseconds }.collect { idle = it }
        }
        advanceTimeBy(1.minutes)
        assertEquals(false, idle)
        advanceTimeBy(1.minutes)
        runCurrent()
        assertEquals(true, idle)
        lastInput = testScheduler.currentTime
        advanceTimeBy(INPUT_POLL_INTERVAL + 1.milliseconds)
        assertEquals(false, idle)
    }

    @Test
    fun ticksBetween_theCounterWrapped_isStillTheTimeBetween() {
        assertEquals(20.milliseconds, ticksBetween(from = -10, to = 10))
        assertEquals(100.milliseconds, ticksBetween(from = Int.MAX_VALUE, to = Int.MIN_VALUE + 99))
    }
}
