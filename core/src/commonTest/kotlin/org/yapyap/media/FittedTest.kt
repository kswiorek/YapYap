package org.yapyap.media

import kotlin.test.Test
import kotlin.test.assertEquals
import org.yapyap.protocol.envelopes.MediaSize

class FittedTest {
    private val fullHd = MediaSize(1920, 1080)

    @Test
    fun fitted_uprightScreenLargerThanTheLimit_shrinksKeepingItsShape() {
        assertEquals(MediaSize(864, 1920), fitted(MediaSize(1080, 2400), fullHd))
    }

    @Test
    fun fitted_sameScreenLyingDown_isTheSameSizeTurned() {
        assertEquals(MediaSize(1920, 864), fitted(MediaSize(2400, 1080), fullHd))
    }

    @Test
    fun fitted_screenWithinTheLimit_isNotEnlargedOnlyMadeEven() {
        assertEquals(MediaSize(480, 852), fitted(MediaSize(481, 853), fullHd))
    }

    @Test
    fun fitted_noLimit_keepsTheScreensSize() {
        assertEquals(MediaSize(1440, 3120), fitted(MediaSize(1440, 3120), null))
    }
}
