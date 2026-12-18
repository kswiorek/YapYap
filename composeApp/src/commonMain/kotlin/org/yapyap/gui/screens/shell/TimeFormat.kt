package org.yapyap.gui.screens.shell

import androidx.compose.runtime.Composable
import kotlinx.datetime.Month
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.chat_date
import yapyap.composeapp.generated.resources.month_april
import yapyap.composeapp.generated.resources.month_august
import yapyap.composeapp.generated.resources.month_december
import yapyap.composeapp.generated.resources.month_february
import yapyap.composeapp.generated.resources.month_january
import yapyap.composeapp.generated.resources.month_july
import yapyap.composeapp.generated.resources.month_june
import yapyap.composeapp.generated.resources.month_march
import yapyap.composeapp.generated.resources.month_may
import yapyap.composeapp.generated.resources.month_november
import yapyap.composeapp.generated.resources.month_october
import yapyap.composeapp.generated.resources.month_september
import kotlin.time.Clock
import kotlin.time.Instant

/** 0 = today, 1 = yesterday, 2+ = older. */
fun dayOffset(t: Instant, now: Instant = Clock.System.now()): Int {
    val tz = TimeZone.currentSystemDefault()
    return (now.toLocalDateTime(tz).date.toEpochDays() - t.toLocalDateTime(tz).date.toEpochDays()).toInt()
}

/** Clock time, 24h ("21:07") or 12h ("9:07 PM"); [am] and [pm] are the localized markers. */
fun formatTime(t: Instant, use24h: Boolean, am: String, pm: String): String {
    val local = t.toLocalDateTime(TimeZone.currentSystemDefault())
    fun two(n: Int) = n.toString().padStart(2, '0')
    if (use24h) return "${two(local.hour)}:${two(local.minute)}"
    val h12 = if (local.hour % 12 == 0) 12 else local.hour % 12
    return "$h12:${two(local.minute)} ${if (local.hour < 12) am else pm}"
}

fun monthRes(m: Month): StringResource = when (m) {
    Month.JANUARY -> Res.string.month_january
    Month.FEBRUARY -> Res.string.month_february
    Month.MARCH -> Res.string.month_march
    Month.APRIL -> Res.string.month_april
    Month.MAY -> Res.string.month_may
    Month.JUNE -> Res.string.month_june
    Month.JULY -> Res.string.month_july
    Month.AUGUST -> Res.string.month_august
    Month.SEPTEMBER -> Res.string.month_september
    Month.OCTOBER -> Res.string.month_october
    Month.NOVEMBER -> Res.string.month_november
    Month.DECEMBER -> Res.string.month_december
}

/** "18 March 2027": the calendar date of [at], localized via resources. */
@Composable
fun dateText(at: Instant): String {
    val local = at.toLocalDateTime(TimeZone.currentSystemDefault())
    return stringResource(Res.string.chat_date, local.day, stringResource(monthRes(local.month)), local.year)
}
