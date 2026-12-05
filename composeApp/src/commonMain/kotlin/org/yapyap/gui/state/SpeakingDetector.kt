package org.yapyap.gui.state

import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** About -36 dBov: quiet speech passes, a noise-suppressed room does not. */
const val SPEAKING_THRESHOLD = 0.015f

// TODO [AV voice activity]: move these two to VoicePrefs when the voice-activity slider lands (§12.4.5).

/** Longer than the core's ~250 ms level updates, so a ring stays lit between words instead of flickering. */
val SPEAKING_HOLD: Duration = 500.milliseconds

/**
 * What counts as speaking (docs/av/design.md §12.4.5), a GUI decision over the core's raw levels: a key is
 * speaking from a level at or above [threshold] until [hold] after its last such level.
 */
class SpeakingDetector<K>(
    private val threshold: Float = SPEAKING_THRESHOLD,
    private val hold: Duration = SPEAKING_HOLD,
) {
    // Read times on the caller's monotonic clock.
    private val lastLoud = mutableMapOf<K, Duration>()

    /** Takes in [levels] read at [now] and returns who is speaking then. */
    fun update(levels: Map<K, Float>, now: Duration): Set<K> {
        levels.forEach { (key, level) -> if (level >= threshold) lastLoud[key] = now }
        lastLoud.values.removeAll { now - it >= hold }
        return lastLoud.keys.toSet()
    }

    fun clear() = lastLoud.clear()
}
