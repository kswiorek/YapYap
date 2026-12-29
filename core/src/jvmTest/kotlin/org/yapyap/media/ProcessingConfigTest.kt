package org.yapyap.media

import kotlin.test.Test
import kotlin.test.assertEquals

/** Each of the user's switches reaches its own part of libwebrtc's audio processing. */
class ProcessingConfigTest {
    @Test
    fun processingConfig_oneSwitchOff_turnsOnlyThatPartOff() {
        assertEquals(listOf(true, true, true), parts(AudioOptions()))
        assertEquals(listOf(false, true, true), parts(AudioOptions(echoCancellation = false)))
        assertEquals(listOf(true, false, true), parts(AudioOptions(noiseSuppression = false)))
        assertEquals(listOf(true, true, false), parts(AudioOptions(autoGainControl = false)))
    }

    private fun parts(options: AudioOptions): List<Boolean> = with(processingConfig(options)) {
        listOf(echoCanceller.enabled, noiseSuppression.enabled, gainController.enabled)
    }
}
