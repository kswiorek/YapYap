package org.yapyap.media

import dev.onvoid.webrtc.media.audio.AudioTrackSink
import dev.onvoid.webrtc.media.audio.CustomAudioSource
import dev.onvoid.webrtc.media.audio.HeadlessAudioDeviceModule
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertTrue

private const val SECONDS = 15

/**
 * The gain a desktop's microphone gets, on real WebRTC without a sound card. Opt-in: run with `-PintegrationTests=true`
 * (see the test task filter in `core/build.gradle.kts`).
 */
class MicrophoneGainIntegrationTest {

    @Test
    fun microphone_quietVoice_goesOutAsLoudAsANormalOne() {
        val quiet = sentLevel(recordedAt = -50.0)
        val normal = sentLevel(recordedAt = -22.0)

        assertTrue(quiet > -28, "the quiet voice went out at $quiet dBFS")
        assertTrue(abs(quiet - normal) < 6, "quiet at $quiet dBFS, normal at $normal")
    }

    @Test
    fun microphone_quietVoiceInStereo_goesOutLouder() {
        val sent = sentLevel(recordedAt = -50.0, channels = 2)

        assertTrue(sent > -28, "the voice went out at $sent dBFS")
    }

    /** The loudness in dBFS, once the gain has settled, of a voice heard at [recordedAt]. */
    private fun sentLevel(recordedAt: Double, channels: Int = 1): Double {
        val native = JvmMediaNative(HeadlessAudioDeviceModule(), MediaConfig())
        val microphone = CustomAudioSource()
        val captured = native.factory.createAudioTrack("captured", microphone)
        val gain = MicrophoneGain(captured, MediaConfig())
        val sent = native.factory.createAudioTrack("sent", gain.source)
        val heard = mutableListOf<Short>()
        val sink = AudioTrackSink { block, _, _, _, _ ->
            val samples = ByteBuffer.wrap(block).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            while (samples.hasRemaining()) heard += samples.get()
        }
        sent.addSink(sink)
        try {
            for (block in voice(recordedAt).asList().chunked(BLOCK_FRAMES)) {
                val bytes = ByteBuffer.allocate(BLOCK_FRAMES * channels * Short.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
                block.forEach { sample -> repeat(channels) { bytes.putShort(sample) } }
                microphone.pushAudio(bytes.array(), Short.SIZE_BITS, SAMPLE_RATE, channels, BLOCK_FRAMES)
            }
        } finally {
            sent.removeSink(sink)
            sent.dispose()
            gain.close()
            captured.dispose()
            microphone.dispose()
            native.close()
        }
        return level(heard.takeLast(heard.size / 3))
    }

    /** A made-up vowel at a gliding pitch, in syllables: pulses through three resonances, which libwebrtc takes for speech. */
    private fun voice(level: Double): ShortArray {
        val resonances = listOf(700.0 to 80.0, 1_220.0 to 90.0, 2_600.0 to 120.0)
        val before = Array(resonances.size) { DoubleArray(2) }
        var phase = 0.0
        val samples = DoubleArray(SAMPLE_RATE * SECONDS) { i ->
            val time = i / SAMPLE_RATE.toDouble()
            phase += (120 + 25 * sin(2 * PI * 0.7 * time)) / SAMPLE_RATE
            val pulse = if (phase >= 1) 1.0 else 0.0
            phase -= pulse
            val sound = resonances.withIndex().sumOf { (k, resonance) ->
                val (frequency, width) = resonance
                val decay = exp(-PI * width / SAMPLE_RATE)
                val glide = frequency * (1 + 0.25 * sin(2 * PI * 1.3 * time + k))
                val last = before[k]
                val next = pulse + 2 * decay * cos(2 * PI * glide / SAMPLE_RATE) * last[0] - decay * decay * last[1]
                last[1] = last[0]
                last[0] = next
                next
            }
            sound * maxOf(0.0, sin(2 * PI * 2 * time))
        }
        val scale = Short.MAX_VALUE * dbToAmplitude(level) / sqrt(samples.sumOf { it * it } / samples.size)
        return ShortArray(samples.size) { (samples[it] * scale).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort() }
    }

    private fun dbToAmplitude(db: Double): Double = Math.pow(10.0, db / 20)

    private fun level(samples: List<Short>): Double =
        20 * log10(sqrt(samples.sumOf { it.toDouble() * it } / samples.size) / Short.MAX_VALUE)
}
