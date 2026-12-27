package org.yapyap.routing.outbound

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.testfixtures.virtualClock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class RetryLoopTest {

    private val start = epochSeconds(1_000)

    /** The virtual time of every pass the loop made, in milliseconds. */
    private val passes = mutableListOf<Long>()

    private fun TestScope.loop(
        maxIdlePoll: Duration,
        earliestRetryAt: () -> Instant? = { null },
        processDue: () -> Unit = {},
    ): RetryLoop {
        val loop = RetryLoop(
            earliestPendingRetryAt = { earliestRetryAt() },
            clock = virtualClock(start),
            processDue = {
                passes += currentTime
                processDue()
            },
            maxIdlePoll = MutableStateFlow(maxIdlePoll),
        )
        loop.runIn(backgroundScope)
        runCurrent()
        return loop
    }

    private fun TestScope.passTime(time: Duration) {
        advanceTimeBy(time)
        runCurrent()
    }

    @Test
    fun runIn_processDueFailure_doesNotStopLoop() = runTest {
        var failed = false
        loop(maxIdlePoll = 1.seconds) {
            if (!failed) {
                failed = true
                error("boom")
            }
        }

        passTime(2_500.milliseconds)

        assertEquals(listOf(0L, 1_000L, 2_000L), passes)
    }

    @Test
    fun runIn_processDueKeepsFailingWithRowsDue_waitsBetweenTries() = runTest {
        loop(maxIdlePoll = 200.milliseconds, earliestRetryAt = { start }) { error("disk full") }

        passTime(1.seconds)

        assertEquals(listOf(0L, 200L, 400L, 600L, 800L, 1_000L), passes)
    }

    @Test
    fun notifyChanged_wakesBeforeIdleTimeout() = runTest {
        val loop = loop(maxIdlePoll = 60.seconds, earliestRetryAt = { epochSeconds(99_999) })
        passTime(300.milliseconds)

        loop.notifyChanged()
        runCurrent()

        assertEquals(listOf(0L, 300L), passes)
    }

    @Test
    fun sleepsUntilEarliestRetryAt() = runTest {
        var retryAt: Instant? = start + 3.seconds
        // The row is dealt with once the loop passes at its time.
        loop(maxIdlePoll = 60.seconds, earliestRetryAt = { retryAt }) { if (currentTime >= 3_000) retryAt = null }

        passTime(2_999.milliseconds)
        assertEquals(listOf(0L), passes)
        passTime(1.milliseconds)

        assertEquals(listOf(0L, 3_000L), passes)
    }
}
