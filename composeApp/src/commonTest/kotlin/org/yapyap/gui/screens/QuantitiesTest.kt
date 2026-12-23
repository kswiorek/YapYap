package org.yapyap.gui.screens

import org.yapyap.gui.screens.settings.PeriodUnit
import org.yapyap.gui.screens.settings.SizeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class QuantitiesTest {
    @Test
    fun size_isShownInTheLargestUnitThatDoesNotRound() {
        assertEquals(SizeUnit.GB, SizeUnit.fitting(5L shl 30))
        assertEquals(SizeUnit.MB, SizeUnit.fitting(1536L shl 20))
        assertEquals(SizeUnit.B, SizeUnit.fitting(1000))
        assertEquals(SizeUnit.B, SizeUnit.fitting(0))
    }

    @Test
    fun size_roundTripsThroughItsUnit() {
        for (bytes in listOf(0L, 1L, 1023L, 1024L, 10_485_760L, 5L shl 30, Long.MAX_VALUE)) {
            val unit = SizeUnit.fitting(bytes)
            assertEquals(bytes, unit.toBytes(bytes / unit.bytes))
        }
    }

    @Test
    fun size_tooLargeToHold_isRefused() {
        assertNull(SizeUnit.GB.toBytes(Long.MAX_VALUE / 1000))
    }

    @Test
    fun period_isShownInTheLargestUnitThatDoesNotRound() {
        assertEquals(PeriodUnit.DAYS, PeriodUnit.fitting(2.days))
        assertEquals(PeriodUnit.HOURS, PeriodUnit.fitting(36.hours))
        assertEquals(PeriodUnit.SECONDS, PeriodUnit.fitting(90.seconds))
        assertEquals(PeriodUnit.MILLISECONDS, PeriodUnit.fitting(1500.milliseconds))
        assertEquals(PeriodUnit.SECONDS, PeriodUnit.fitting(Duration.INFINITE))
    }

    @Test
    fun period_roundTripsThroughItsUnit() {
        for (value in listOf(Duration.ZERO, 250.milliseconds, 90.seconds, 15.minutes, 6.hours, 30.days, 400.days)) {
            val unit = PeriodUnit.fitting(value)
            assertEquals(value, unit.toDuration(unit.amountOf(value)))
        }
    }

    @Test
    fun period_tooLongToHold_isRefused() {
        assertNull(PeriodUnit.DAYS.toDuration(Long.MAX_VALUE))
    }
}
