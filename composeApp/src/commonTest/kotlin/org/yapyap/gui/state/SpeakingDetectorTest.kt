package org.yapyap.gui.state

import kotlin.test.Test
import kotlin.test.assertEquals

class SpeakingDetectorTest {
    @Test
    fun update_levelAtThreshold_isSpeaking() {
        val detector = SpeakingDetector<String>()
        assertEquals(setOf("a"), detector.update(mapOf("a" to SPEAKING_THRESHOLD), nowMillis = 0))
    }

    @Test
    fun update_levelAboveThreshold_isSpeaking() {
        val detector = SpeakingDetector<String>()
        assertEquals(setOf("a"), detector.update(mapOf("a" to 0.5f), nowMillis = 0))
    }

    @Test
    fun update_levelBelowThreshold_isNotSpeaking() {
        val detector = SpeakingDetector<String>()
        assertEquals(emptySet(), detector.update(mapOf("a" to 0.014f), nowMillis = 0))
    }

    @Test
    fun update_quietWithinHoldAfterLoud_stillSpeaking() {
        val detector = SpeakingDetector<String>(holdMillis = 500)
        detector.update(mapOf("a" to 0.5f), nowMillis = 0)
        assertEquals(setOf("a"), detector.update(mapOf("a" to 0f), nowMillis = 499))
    }

    @Test
    fun update_quietAtExactlyHoldMillis_stopsSpeaking() {
        val detector = SpeakingDetector<String>(holdMillis = 500)
        detector.update(mapOf("a" to 0.5f), nowMillis = 0)
        assertEquals(emptySet(), detector.update(mapOf("a" to 0f), nowMillis = 500))
    }

    @Test
    fun update_loudAgainDuringHold_extendsHoldFromNewLevel() {
        val detector = SpeakingDetector<String>(holdMillis = 500)
        detector.update(mapOf("a" to 0.5f), nowMillis = 0)
        detector.update(mapOf("a" to 0.5f), nowMillis = 400)
        assertEquals(setOf("a"), detector.update(mapOf("a" to 0f), nowMillis = 800))
        assertEquals(emptySet(), detector.update(mapOf("a" to 0f), nowMillis = 900))
    }

    @Test
    fun update_keysHoldIndependently_laterKeyStillSpeaking() {
        val detector = SpeakingDetector<String>(holdMillis = 500)
        detector.update(mapOf("a" to 0.5f), nowMillis = 0)
        detector.update(mapOf("b" to 0.5f), nowMillis = 300)
        assertEquals(setOf("b"), detector.update(mapOf("a" to 0f, "b" to 0f), nowMillis = 600))
    }

    @Test
    fun clear_forgetsSpeakersDuringHold() {
        val detector = SpeakingDetector<String>(holdMillis = 500)
        detector.update(mapOf("a" to 0.5f), nowMillis = 0)
        detector.clear()
        assertEquals(emptySet(), detector.update(mapOf("a" to 0f), nowMillis = 100))
    }
}
