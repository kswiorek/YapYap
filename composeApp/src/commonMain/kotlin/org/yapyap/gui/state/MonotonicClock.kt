package org.yapyap.gui.state

import kotlin.time.Duration
import kotlin.time.TimeSource

/** A monotonic clock starting at zero, for elapsed-time decisions and test injection. */
internal fun monotonicClock(): () -> Duration {
    val start = TimeSource.Monotonic.markNow()
    return { start.elapsedNow() }
}
