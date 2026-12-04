package org.yapyap.gui.state

/** About -36 dBov: quiet speech passes, a noise-suppressed room does not. */
const val SPEAKING_THRESHOLD = 0.015f

/** Longer than the core's ~250 ms level updates, so a ring stays lit between words instead of flickering. */
const val SPEAKING_HOLD_MILLIS = 500L

/**
 * What counts as speaking (docs/av/design.md §12.4.5), a GUI decision over the core's raw levels: a key is
 * speaking from a level at or above [threshold] until [holdMillis] after its last such level.
 */
class SpeakingDetector<K>(
    private val threshold: Float = SPEAKING_THRESHOLD,
    private val holdMillis: Long = SPEAKING_HOLD_MILLIS,
) {
    private val lastLoud = mutableMapOf<K, Long>()

    /** Takes in [levels] read at [nowMillis] and returns who is speaking then. */
    fun update(levels: Map<K, Float>, nowMillis: Long): Set<K> {
        levels.forEach { (key, level) -> if (level >= threshold) lastLoud[key] = nowMillis }
        lastLoud.values.removeAll { nowMillis - it >= holdMillis }
        return lastLoud.keys.toSet()
    }

    fun clear() = lastLoud.clear()
}
