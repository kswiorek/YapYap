package org.yapyap.media

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CoreAudioDesktopAudioTest {
    @Test
    fun available_fromMacOs14_4() {
        assertTrue(CoreAudioDesktopAudio.available("14.4"))
        assertTrue(CoreAudioDesktopAudio.available("15.8.2"))
        assertFalse(CoreAudioDesktopAudio.available("14.3.1"))
        assertFalse(CoreAudioDesktopAudio.available("13.7"))
        assertFalse(CoreAudioDesktopAudio.available(""))
    }

    @Test
    fun convert_sameRate_keepsEveryFrameOneLater() {
        val converter = FloatStereoConverter()

        val size = converter.convert(floatArrayOf(0.5f, -0.5f, 1f, -1f), count = 4, channels = 2, rate = 48_000.0)

        assertEquals(listOf(0, 0, 16383, -16383), converter.samples(size))
    }

    @Test
    fun convert_mono_fillsBothSides() {
        val converter = FloatStereoConverter()

        val size = converter.convert(floatArrayOf(0.5f, 0f), count = 2, channels = 1, rate = 48_000.0)

        assertEquals(listOf(0, 0, 16383, 16383), converter.samples(size))
    }

    @Test
    fun convert_otherRate_keepsTheToneAcrossCalls() {
        val converter = FloatStereoConverter()
        val rate = 44_100.0
        val out = mutableListOf<Int>()
        // One second of a 441 Hz tone in uneven pieces.
        var frame = 0
        while (frame < 44_100) {
            val frames = minOf(512 + frame % 7, 44_100 - frame)
            val piece = FloatArray(frames * 2) { sin(2 * PI * 441 * (frame + it / 2) / rate).toFloat() * 0.5f }
            out += converter.samples(converter.convert(piece, piece.size, channels = 2, rate))
            frame += frames
        }

        assertTrue(abs(out.size / 2 - 48_000) <= 2, "48000 frames, got ${out.size / 2}")
        val left = out.filterIndexed { index, _ -> index % 2 == 0 }
        val largestStep = left.zipWithNext { a, b -> abs(b - a) }.max()
        // The tone's own steepest step at 48 kHz: a piece joined wrongly would jump further.
        assertTrue(largestStep <= 0.5 * Short.MAX_VALUE * 2 * PI * 441 / 48_000 + 50, "Largest step $largestStep")
    }

    private fun FloatStereoConverter.samples(size: Int): List<Int> =
        (0 until size / 2).map { (pcm[2 * it].toInt() and 0xFF) or (pcm[2 * it + 1].toInt() shl 8) }
}
