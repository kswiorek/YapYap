package org.yapyap.media

import kotlin.test.Test
import kotlin.test.assertEquals

class FittedTest {
    private val fullHd = VideoSize(1920, 1080)

    @Test
    fun fitted_uprightScreenLargerThanTheLimit_shrinksKeepingItsShape() {
        assertEquals(VideoSize(864, 1920), fitted(VideoSize(1080, 2400), fullHd))
    }

    @Test
    fun fitted_sameScreenLyingDown_isTheSameSizeTurned() {
        assertEquals(VideoSize(1920, 864), fitted(VideoSize(2400, 1080), fullHd))
    }

    @Test
    fun fitted_screenWithinTheLimit_isNotEnlargedOnlyMadeEven() {
        assertEquals(VideoSize(480, 852), fitted(VideoSize(481, 853), fullHd))
    }

    @Test
    fun fitted_noLimit_keepsTheScreensSize() {
        assertEquals(VideoSize(1440, 3120), fitted(VideoSize(1440, 3120), null))
    }
}
