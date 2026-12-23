package org.yapyap.gui.screens.settings

import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** What a size is typed in, smallest first; 1024-based like every size the app shows. */
enum class SizeUnit(val bytes: Long) {
    B(1L),
    KB(1L shl 10),
    MB(1L shl 20),
    GB(1L shl 30);

    /** [amount] of this unit in bytes; null when that is more than a setting can hold. */
    fun toBytes(amount: Long): Long? = if (amount > Long.MAX_VALUE / bytes) null else amount * bytes

    companion object {
        /** The largest unit that writes [bytes] as a whole number, so showing a value never rounds it. */
        fun fitting(bytes: Long): SizeUnit = entries.last { bytes % it.bytes == 0L && (bytes != 0L || it == B) }
    }
}

/** What a duration is typed in, shortest first. */
enum class PeriodUnit(val length: Duration) {
    MILLISECONDS(1.milliseconds),
    SECONDS(1.seconds),
    MINUTES(1.minutes),
    HOURS(1.hours),
    DAYS(1.days);

    /** [amount] of this unit; null when that is longer than a duration can hold exactly. */
    fun toDuration(amount: Long): Duration? =
        if (amount > MAX_MILLISECONDS / length.inWholeMilliseconds) {
            null
        } else {
            (amount * length.inWholeMilliseconds).milliseconds
        }

    /** [value] in whole units of this one. */
    fun amountOf(value: Duration): Long = value.inWholeMilliseconds / length.inWholeMilliseconds

    companion object {
        /** About 146 million years, the longest finite [Duration]. */
        private const val MAX_MILLISECONDS = Long.MAX_VALUE / 2 - 1

        /** The largest unit that writes [value] as a whole number; seconds for an endless or an empty one. */
        fun fitting(value: Duration): PeriodUnit {
            if (value.isInfinite() || value == Duration.ZERO) return SECONDS
            val milliseconds = value.inWholeMilliseconds
            return entries.last { milliseconds % it.length.inWholeMilliseconds == 0L }
        }
    }
}
