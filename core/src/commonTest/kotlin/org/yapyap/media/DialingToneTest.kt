package org.yapyap.media

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DialingToneTest {
    private val tone = dialingTone()

    @Test
    fun dialingTone_onePeriod_isASecondOfSoundAndFourOfSilence() {
        assertEquals(5 * TONE_SAMPLE_RATE, tone.size)
        assertTrue(tone.take(TONE_SAMPLE_RATE).any { abs(it.toInt()) > 5_000 })
        assertTrue(tone.drop(TONE_SAMPLE_RATE).all { it.toInt() == 0 })
    }

    @Test
    fun dialingTone_startAndEndOfTheSound_doNotJump() {
        val largestStep = tone.asList().zipWithNext { a, b -> abs(a - b) }.max()
        // A 425 Hz sine at this loudness moves by no more than this between samples.
        assertTrue(largestStep < 600, "jumped by $largestStep")
        assertEquals(0, tone.first().toInt())
    }
}
