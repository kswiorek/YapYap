package org.yapyap.gui.state

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds

class SpeakingDetectorTest {
    @Test
    fun update_levelAtThreshold_isSpeaking() {
        val detector = SpeakingDetector<String>()
        assertEquals(setOf("a"), detector.update(mapOf("a" to SPEAKING_THRESHOLD), now = 0.milliseconds))
    }

    @Test
    fun update_levelAboveThreshold_isSpeaking() {
        val detector = SpeakingDetector<String>()
        assertEquals(setOf("a"), detector.update(mapOf("a" to 0.5f), now = 0.milliseconds))
    }

    @Test
    fun update_levelBelowThreshold_isNotSpeaking() {
        val detector = SpeakingDetector<String>()
        assertEquals(emptySet(), detector.update(mapOf("a" to 0.014f), now = 0.milliseconds))
    }

    @Test
    fun update_quietWithinHoldAfterLoud_stillSpeaking() {
        val detector = SpeakingDetector<String>(hold = 500.milliseconds)
        detector.update(mapOf("a" to 0.5f), now = 0.milliseconds)
        assertEquals(setOf("a"), detector.update(mapOf("a" to 0f), now = 499.milliseconds))
    }

    @Test
    fun update_quietAtExactlyHoldMillis_stopsSpeaking() {
        val detector = SpeakingDetector<String>(hold = 500.milliseconds)
        detector.update(mapOf("a" to 0.5f), now = 0.milliseconds)
        assertEquals(emptySet(), detector.update(mapOf("a" to 0f), now = 500.milliseconds))
    }

    @Test
    fun update_loudAgainDuringHold_extendsHoldFromNewLevel() {
        val detector = SpeakingDetector<String>(hold = 500.milliseconds)
        detector.update(mapOf("a" to 0.5f), now = 0.milliseconds)
        detector.update(mapOf("a" to 0.5f), now = 400.milliseconds)
        assertEquals(setOf("a"), detector.update(mapOf("a" to 0f), now = 800.milliseconds))
        assertEquals(emptySet(), detector.update(mapOf("a" to 0f), now = 900.milliseconds))
    }

    @Test
    fun update_keysHoldIndependently_laterKeyStillSpeaking() {
        val detector = SpeakingDetector<String>(hold = 500.milliseconds)
        detector.update(mapOf("a" to 0.5f), now = 0.milliseconds)
        detector.update(mapOf("b" to 0.5f), now = 300.milliseconds)
        assertEquals(setOf("b"), detector.update(mapOf("a" to 0f, "b" to 0f), now = 600.milliseconds))
    }

    @Test
    fun clear_forgetsSpeakersDuringHold() {
        val detector = SpeakingDetector<String>(hold = 500.milliseconds)
        detector.update(mapOf("a" to 0.5f), now = 0.milliseconds)
        detector.clear()
        assertEquals(emptySet(), detector.update(mapOf("a" to 0f), now = 100.milliseconds))
    }
}
