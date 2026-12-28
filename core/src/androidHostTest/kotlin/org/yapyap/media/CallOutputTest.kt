package org.yapyap.media

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CallOutputTest {

    @Test
    fun of_anOutputsOwnId_isThatOutput() {
        val outputs = listOf(
            CallOutput(AudioRoute.EARPIECE, address = null),
            CallOutput(AudioRoute.HEADSET, address = "USB-C Headset"),
            CallOutput(AudioRoute.BLUETOOTH, address = "00:11:22:33:AA:BB"),
        )
        outputs.forEach { assertEquals(it, CallOutput.of(it.id)) }
    }

    @Test
    fun of_anIdThatIsNoOutputs_isNull() {
        assertNull(CallOutput.of(MediaDeviceId("mic:phone")))
        assertNull(CallOutput.of(MediaDeviceId("speaker:radio")))
    }
}
