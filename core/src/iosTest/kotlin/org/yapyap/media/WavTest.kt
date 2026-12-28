package org.yapyap.media

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import platform.AVFAudio.AVAudioPlayer
import platform.Foundation.NSData
import platform.Foundation.dataWithBytes
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalForeignApi::class)
class WavTest {

    @Test
    fun wavOf_dialingTone_iosReadsItsWholePeriod() {
        val wav = wavOf(dialingTone())
        val data = wav.usePinned { NSData.dataWithBytes(it.addressOf(0), wav.size.convert()) }

        val player = AVAudioPlayer(data = data, error = null)

        assertEquals(5.0, player.duration, absoluteTolerance = 0.001)
        assertEquals(1uL, player.numberOfChannels)
    }
}
