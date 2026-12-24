package org.yapyap.routing.router

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class RouterConfigCandidateRetryTest {

    @Test
    fun candidateRetryDelayAfter_defaults_doubleFromThirtySecondsToAnHour() {
        val config = RouterConfig()

        assertEquals(
            listOf(30.seconds, 1.minutes, 2.minutes, 4.minutes, 8.minutes, 16.minutes, 32.minutes, 1.hours, 1.hours),
            (0..8).map { config.candidateRetryDelayAfter(it) },
        )
    }

    @Test
    fun candidateRetryDelayAfter_endlessAttempts_staysAtTheCap() {
        val config = RouterConfig()

        for (attempts in listOf(31, 32, 63, 64, Int.MAX_VALUE)) {
            assertEquals(1.hours, config.candidateRetryDelayAfter(attempts), "attempts $attempts")
        }
    }

    @Test
    fun init_capBelowTheFirstDelay_isRefused() {
        assertFailsWith<IllegalArgumentException> {
            RouterConfig(candidateRetryDelay = 2.minutes, candidateMaxRetryDelay = 1.minutes)
        }
    }
}
