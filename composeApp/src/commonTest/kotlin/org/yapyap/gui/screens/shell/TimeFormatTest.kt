package org.yapyap.gui.screens.shell

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlin.test.Test
import kotlin.test.assertEquals

class TimeFormatTest {
    private fun at(hour: Int, minute: Int) =
        LocalDateTime(2026, 3, 9, hour, minute).toInstant(TimeZone.currentSystemDefault())

    @Test
    fun formatTime_24h_padsHourAndMinute() = assertEquals("09:05", formatTime(at(9, 5), true, "AM", "PM"))

    @Test
    fun formatTime_12hAfternoon_usesPmMarker() = assertEquals("9:07 PM", formatTime(at(21, 7), false, "AM", "PM"))

    @Test
    fun formatTime_12hMidnight_isTwelveAm() =
        assertEquals("12:00 vorm.", formatTime(at(0, 0), false, "vorm.", "nachm."))

    @Test
    fun formatTime_12hNoon_isTwelvePm() = assertEquals("12:30 PM", formatTime(at(12, 30), false, "AM", "PM"))
}
