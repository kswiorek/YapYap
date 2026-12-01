package org.yapyap.gui.screens.shell

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import kotlinx.datetime.Month
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import org.jetbrains.compose.resources.stringResource
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.time_am
import yapyap.composeapp.generated.resources.time_pm
import yapyap.composeapp.generated.resources.timestamp_ago
import yapyap.composeapp.generated.resources.timestamp_in
import yapyap.composeapp.generated.resources.timestamp_now
import kotlin.math.abs
import kotlin.time.Clock
import kotlin.time.Instant

/** The localized words a Discord timestamp is written with. */
class TimestampWords(
    val months: List<String>,
    val am: String,
    val pm: String,
    val ago: (String) -> String,
    val inFuture: (String) -> String,
    val now: String,
)

/**
 * A Discord `<t:seconds:style>` timestamp in the reader's time zone: `t` short time, `T` with
 * seconds, `d` short date, `D` long date, `f` (the default) long date and time, `F` the same,
 * `R` relative ("3h ago", "in 2d"). An unknown style reads as `f`.
 */
fun formatDiscordTimestamp(
    seconds: Long,
    style: Char,
    use24h: Boolean,
    words: TimestampWords,
    now: Instant = Clock.System.now(),
): String {
    val instant = Instant.fromEpochSeconds(seconds.coerceIn(-MAX_SECONDS, MAX_SECONDS))
    val local = instant.toLocalDateTime(TimeZone.currentSystemDefault())
    fun two(n: Int) = n.toString().padStart(2, '0')
    val time = formatTime(instant, use24h, words.am, words.pm)
    val longDate = "${local.day} ${words.months[local.month.ordinal]} ${local.year}"
    return when (style) {
        't' -> time
        'T' -> if (use24h) "$time:${two(local.second)}" else time
        'd' -> "${two(local.day)}/${two(local.month.ordinal + 1)}/${local.year}"
        'D' -> longDate
        'R' -> relative(instant, now, words)
        else -> "$longDate $time"
    }
}

private const val MAX_SECONDS = 253_402_300_799L // 9999-12-31

private fun relative(instant: Instant, now: Instant, words: TimestampWords): String {
    val delta = (instant - now).inWholeSeconds
    val span = abs(delta)
    val amount = when {
        span < 45 -> return words.now
        span < 3_600 -> "${span / 60}m"
        span < 86_400 -> "${span / 3_600}h"
        span < 2_592_000 -> "${span / 86_400}d"
        span < 31_536_000 -> "${span / 2_592_000}mo"
        else -> "${span / 31_536_000}y"
    }
    return if (delta < 0) words.ago(amount) else words.inFuture(amount)
}

/** [formatDiscordTimestamp] with this composition's words, as a `(seconds, style) -> text` function. */
@Composable
fun rememberTimestampFormatter(use24h: Boolean): (Long, Char) -> String {
    val months = Month.entries.map { stringResource(monthRes(it)) }
    val am = stringResource(Res.string.time_am)
    val pm = stringResource(Res.string.time_pm)
    val ago = stringResource(Res.string.timestamp_ago, "\u0000")
    val inFuture = stringResource(Res.string.timestamp_in, "\u0000")
    val now = stringResource(Res.string.timestamp_now)
    return remember(use24h, months, am, pm, ago, inFuture, now) {
        val words =
            TimestampWords(months, am, pm, { ago.replace("\u0000", it) }, { inFuture.replace("\u0000", it) }, now)
        val format: (Long, Char) -> String = { seconds, style -> formatDiscordTimestamp(seconds, style, use24h, words) }
        format
    }
}
