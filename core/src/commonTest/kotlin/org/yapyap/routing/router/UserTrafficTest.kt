package org.yapyap.routing.router

import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class UserTrafficTest {
    private val start = epochSeconds(10_000L)
    private val clock = FakeClock(start)
    private val traffic = UserTraffic(clock)

    @Test
    fun mark_moreOftenThanOnceASecond_keepsTheFirstTime() {
        assertNull(traffic.lastAt.value)
        traffic.mark()
        clock.advanceTo(start + 999.milliseconds)
        traffic.mark()
        assertEquals(start, traffic.lastAt.value)

        clock.advanceTo(start + 1.seconds)
        traffic.mark()
        assertEquals(start + 1.seconds, traffic.lastAt.value)
    }

    @Test
    fun mark_afterTheClockWasSetBack_followsIt() {
        traffic.mark()
        clock.advanceTo(start - 60.seconds)
        traffic.mark()

        assertEquals(start - 60.seconds, traffic.lastAt.value)
    }
}
