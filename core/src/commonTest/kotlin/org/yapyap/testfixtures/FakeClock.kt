package org.yapyap.testfixtures

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

/**
 * A deterministic [Clock] for tests: time advances only when the test says so.
 */
class FakeClock(start: Instant = Instant.fromEpochSeconds(0)) : Clock {
    var now: Instant = start
        private set

    override fun now(): Instant = now

    fun advanceTo(instant: Instant) {
        now = instant
    }

    fun advanceBy(duration: Duration) {
        now += duration
    }
}

/**
 * Shorthand for tests that reason in whole epoch seconds without carrying the unit in every name.
 */
fun epochSeconds(seconds: Long): Instant = Instant.fromEpochSeconds(seconds)

/** A clock that follows a `runTest` body's virtual time, so waiting and reading the clock can't disagree. */
@OptIn(ExperimentalCoroutinesApi::class)
fun TestScope.virtualClock(start: Instant = epochSeconds(0)): Clock = object : Clock {
    override fun now(): Instant = start + testScheduler.currentTime.milliseconds
}
