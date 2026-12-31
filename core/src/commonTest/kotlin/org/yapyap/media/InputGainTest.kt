package org.yapyap.media

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource

private const val FRAMES = 480

class InputGainTest {
    private val time = TestTimeSource()
    private val gain = InputGain(MediaConfig(inputLimitDbfs = -1f, inputLevelFresh = 250.milliseconds), time)

    @Test
    fun process_noGain_leavesTheSoundAsItIs() {
        val sound = tone(32_767f)

        assertContentEquals(sound, gain.Stage().sent(sound))
    }

    @Test
    fun process_quietSound_isMultipliedByTheGain() {
        gain.gain = 3f
        val stage = gain.Stage()
        stage.sent(tone(1_000f))

        assertContentEquals(tone(3_000f), stage.sent(tone(1_000f)), 1f)
    }

    @Test
    fun process_gainBelowOne_isQuieterAndZeroSilent() {
        gain.gain = 0.5f
        val stage = gain.Stage()
        stage.sent(tone(1_000f))
        assertContentEquals(tone(500f), stage.sent(tone(1_000f)), 1f)

        gain.gain = 0f
        stage.sent(tone(1_000f))
        assertEquals(0f, stage.sent(tone(1_000f)).maxOf { abs(it) })
    }

    @Test
    fun process_loudSoundAtFullGain_staysUnderTheLimitAndKeepsItsShape() {
        gain.gain = 5f
        val stage = gain.Stage()
        val sent = List(20) { stage.sent(tone(20_000f)) }

        assertTrue(sent.all { block -> block.all { abs(it) <= 29_205f } }, "over -1 dBFS")
        // Turned down, not cut off: the settled tone is still a sine, at the limit.
        assertContentEquals(tone(29_204f), sent.last(), 600f)
    }

    @Test
    fun process_gainSwitchedMidway_comesInOverTheBlock() {
        val stage = gain.Stage()
        stage.sent(FloatArray(FRAMES) { 1_000f })
        gain.gain = 2f
        val sent = stage.sent(FloatArray(FRAMES) { 1_000f })

        assertTrue(sent.first() < 1_010f && sent.last() > 1_990f, "from ${sent.first()} to ${sent.last()}")
        assertTrue(sent.toList().zipWithNext().all { (a, b) -> b - a < 10f }, "a jump")
    }

    @Test
    fun process_twoChannels_areTurnedDownAlike() {
        gain.gain = 4f
        val stage = gain.Stage()
        val sound = FloatArray(FRAMES * 2) { if (it % 2 == 0) 20_000f else 5_000f }
        stage.sent(sound, channels = 2)
        val sent = stage.sent(sound, channels = 2)

        assertEquals(4f, sent[FRAMES] / sent[FRAMES + 1], 0.01f)
    }

    @Test
    fun levelBefore_limitedVoice_isTheOneWithoutTheGain() {
        gain.gain = 5f
        val stage = gain.Stage()
        repeat(33) { stage.sent(tone(16_384f)) }

        assertEquals(0.5, gain.levelBefore(0.89), 0.01)
    }

    @Test
    fun levelBefore_noSoundCameThroughLately_isTheSentOne() {
        gain.gain = 5f
        val stage = gain.Stage()
        repeat(33) { stage.sent(tone(16_384f)) }
        time += 300.milliseconds

        assertEquals(0.1, gain.levelBefore(0.1))
    }

    @Test
    fun levelBefore_noGain_isTheSentOne() {
        assertEquals(0.3, gain.levelBefore(0.3))
    }

    private fun tone(amplitude: Float) = FloatArray(FRAMES) { (amplitude * sin(2 * PI * 5 * it / FRAMES)).toFloat() }

    private fun InputGain.Stage.sent(sound: FloatArray, channels: Int = 1): FloatArray {
        val out = sound.copyOf()
        process(
            sound.size / channels,
            channels,
            read = { frame, channel -> out[frame * channels + channel] },
            write = { frame, channel, sample -> out[frame * channels + channel] = sample },
        )
        return out
    }

    private fun assertContentEquals(expected: FloatArray, actual: FloatArray, tolerance: Float) =
        assertTrue(expected.indices.all { abs(expected[it] - actual[it]) <= tolerance }, "off by more than $tolerance")
}
