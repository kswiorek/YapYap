package org.yapyap.media

import kotlin.math.PI
import kotlin.math.min
import kotlin.math.sin
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.DurationUnit

/** The rate of [dialingTone]'s samples: what libwebrtc plays at, so it goes out as it is. */
internal const val TONE_SAMPLE_RATE = 48_000

private const val FREQUENCY = 425.0
private const val LOUDNESS = 0.25
private val SOUND = 1.seconds
private val PERIOD = 5.seconds

/** The sound fades in and out over this, so it does not click. */
private val FADE = 20.milliseconds

/**
 * One period of the tone a caller hears while it rings at the other end, to be played over and over: Europe's ringing
 * tone, one second of 425 Hz and four of silence. One channel of 16-bit samples.
 */
internal fun dialingTone(): ShortArray {
    val sound = samples(SOUND)
    val fade = samples(FADE).toDouble()
    return ShortArray(samples(PERIOD)) { i ->
        if (i >= sound) return@ShortArray 0
        val envelope = min(1.0, min(i / fade, (sound - i) / fade))
        (sin(2 * PI * FREQUENCY * i / TONE_SAMPLE_RATE) * envelope * LOUDNESS * Short.MAX_VALUE).toInt().toShort()
    }
}

private fun samples(duration: Duration): Int = (duration.toDouble(DurationUnit.SECONDS) * TONE_SAMPLE_RATE).toInt()
