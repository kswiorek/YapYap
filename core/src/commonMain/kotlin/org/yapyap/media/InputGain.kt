package org.yapyap.media

import kotlin.concurrent.Volatile
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.pow
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

private val BLOCK = 10.milliseconds
private const val LEVEL_BLOCKS = 11

/**
 * The user's own amplification of the microphone, the last step before it is sent (docs/modules/av/design.md §8.3): every
 * platform hands its microphone's sound through a [Stage], so [gain] takes effect at once and means the same on each.
 */
internal class InputGain(private val config: MediaConfig, private val timeSource: TimeSource = TimeSource.Monotonic) {
    /** What the microphone is multiplied by, 1 as it is. Any thread may set it. */
    @Volatile
    var gain: Float = 1f

    // The microphone's level before the gain, and when it was measured; the recording thread writes them.
    @Volatile
    private var before = 0.0

    @Volatile
    private var measuredAt: TimeMark? = null

    /**
     * The level, 0 to 1, a microphone sent at [sent] has without the gain. libwebrtc measures behind the gain, and a
     * limited voice says nothing of how loud it was, so this is a [Stage]'s own measurement. A phone's library leaves the
     * stage out while the microphone is switched off: then [sent] has no gain in it.
     */
    fun levelBefore(sent: Double): Double {
        val measured = measuredAt ?: return sent
        return if (gain != 1f && measured.elapsedNow() <= config.inputLevelFresh) before else sent
    }

    /** One microphone's way through the gain; used by one thread at a time. */
    inner class Stage {
        private val ceiling = Short.MAX_VALUE * 10f.pow(config.inputLimitDbfs / 20f)
        private var applied = 1f
        private var envelope = 0f
        private var loudest = 0f
        private var blocks = 0

        /**
         * Amplifies 10 ms of sound: [frames] samples of each of [channels], as [read] gives them (by frame and channel, in
         * the range of 16 bits) and [write] takes them. What would come out louder than [MediaConfig.inputLimitDbfs] is
         * turned down instead of cut off, all channels alike. Without a gain it touches nothing.
         */
        inline fun process(
            frames: Int,
            channels: Int,
            read: (frame: Int, channel: Int) -> Float,
            write: (frame: Int, channel: Int, sample: Float) -> Unit,
        ) {
            val wanted = gain
            if (wanted == 1f && applied == 1f) {
                envelope = 0f
                return
            }
            // A new gain comes in over the block, as a jump would click.
            val step = (wanted - applied) / frames
            val release = exp(-(BLOCK / config.inputLimitRelease) / frames).toFloat()
            for (frame in 0 until frames) {
                applied += step
                var peak = 0f
                for (channel in 0 until channels) peak = max(peak, abs(read(frame, channel)))
                loudest = max(loudest, peak)
                envelope = max(peak * applied, envelope * release)
                val factor = if (envelope > ceiling) applied * ceiling / envelope else applied
                for (channel in 0 until channels) write(frame, channel, read(frame, channel) * factor)
            }
            applied = wanted
            measure()
        }

        /** As libwebrtc measures a level: the loudest sample, renewed every 11 blocks and fading by a quarter. */
        private fun measure() {
            if (++blocks < LEVEL_BLOCKS) return
            blocks = 0
            before = (loudest / Short.MAX_VALUE).toDouble().coerceAtMost(1.0)
            measuredAt = timeSource.markNow()
            loudest /= 4
        }
    }
}
