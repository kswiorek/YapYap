package org.yapyap.gui.screens.shell

import org.yapyap.orchestrator.runtime.message.CallLogSummary
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class CallLogRowTest {

    private fun summary(duration: kotlin.time.Duration?, ongoing: Boolean = false, missed: Boolean = false) =
        CallLogSummary(duration, ongoing, missed)

    @Test
    fun ongoingCall_readsAsStarted() {
        assertEquals(CallLogLine.Started, callLogLine(summary(null, ongoing = true), own = false))
    }

    @Test
    fun missedCallForAPeer_readsAsMissedWithItsDuration() {
        assertEquals(
            CallLogLine.Missed(CallDuration.Minutes(2)),
            callLogLine(summary(2.minutes, missed = true), own = false),
        )
    }

    @Test
    fun missedCallWithoutDuration_readsAsMissedWithoutDuration() {
        assertEquals(CallLogLine.Missed(null), callLogLine(summary(null, missed = true), own = false))
    }

    @Test
    fun missedCallOwnedByTheLocalAccount_readsAsAnEndedCall() {
        assertEquals(CallLogLine.Started, callLogLine(summary(null, missed = true), own = true))
        assertEquals(
            CallLogLine.StartedLasted(CallDuration.Minutes(2)),
            callLogLine(summary(2.minutes, missed = true), own = true),
        )
    }

    @Test
    fun endedCallWithDuration_readsAsStartedThatLasted() {
        assertEquals(
            CallLogLine.StartedLasted(CallDuration.FewSeconds),
            callLogLine(summary(30.seconds), own = false),
        )
    }

    @Test
    fun endedCallWithoutDuration_readsAsStarted() {
        assertEquals(CallLogLine.Started, callLogLine(summary(null), own = false))
    }

    @Test
    fun missingSummary_readsAsStarted() {
        assertEquals(CallLogLine.Started, callLogLine(null, own = false))
    }

    @Test
    fun duration_underAMinute_isAFewSeconds() {
        assertEquals(CallDuration.FewSeconds, callDuration(0.seconds))
        assertEquals(CallDuration.FewSeconds, callDuration(59.seconds + 999.milliseconds))
    }

    @Test
    fun duration_wholeMinutes_roundDownUpToAnHour() {
        assertEquals(CallDuration.Minutes(1), callDuration(1.minutes))
        assertEquals(CallDuration.Minutes(59), callDuration(59.minutes + 59.seconds))
    }

    @Test
    fun duration_fromAnHour_countsWholeHoursRoundedDown() {
        assertEquals(CallDuration.Hours(1), callDuration(1.hours))
        assertEquals(CallDuration.Hours(2), callDuration(2.hours + 59.minutes))
    }
}
