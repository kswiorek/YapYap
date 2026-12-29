package org.yapyap

import org.yapyap.routing.router.NodeActivity
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource

/**
 * How long a node nobody looks at keeps running (docs/modules/mobile/push-notifications.md §3.2).
 *
 * @property idle without traffic a user would miss, counted from the first link.
 * @property giveUp without a link, or without such traffic while something still holds the node open.
 * @property settle without a further packet before a push wake's messages count as in, and its foreground service ends.
 */
data class IdleTimes(
    val idle: Duration = 30.seconds,
    val giveUp: Duration = 3.minutes,
    val settle: Duration = 2.seconds,
) {
    init {
        require(settle >= Duration.ZERO) { "settle must be >= 0" }
        require(idle > Duration.ZERO) { "idle must be > 0" }
        require(giveUp >= idle) { "giveUp must be at least idle" }
    }
}

/**
 * What one background run waits on.
 *
 * @property restarts how often a wake or leaving the app asked for the time to start again.
 */
data class IdleInputs(val activity: NodeActivity, val ringing: Boolean, val restarts: Int) {
    /** Something under way holds the node open. */
    internal val held: Boolean get() = activity.syncing || activity.delivering
}

/** One background run's timer: [update] it with every change, and the run is over once [left] has passed. */
class IdleTimer(private val times: IdleTimes, private val timeSource: TimeSource.WithComparableMarks) {
    private var last: IdleInputs? = null
    private var wasLinked = false

    /** The last real progress: a packet, the first link, a restart. */
    private var progressAt = timeSource.markNow()

    /** The last change of any kind; a sync that just ended leaves time for its messages to come. */
    private var changedAt = progressAt

    fun update(now: IdleInputs) {
        val before = last
        last = now
        val restarted = before == null || before.restarts != now.restarts
        // A run or a wake waits for a link that is open now, not for one that was.
        val firstLink = now.activity.linked && (restarted || !wasLinked)
        wasLinked = now.activity.linked || (wasLinked && !restarted)
        val packetAt: Instant? = now.activity.lastPacketAt
        val traffic = before != null && packetAt != null && packetAt != before.activity.lastPacketAt
        val ringingChanged = before != null && before.ringing != now.ringing
        if (restarted || firstLink || traffic || ringingChanged) {
            progressAt = timeSource.markNow()
            changedAt = progressAt
        } else if (before.held != now.held) {
            changedAt = timeSource.markNow()
        }
    }

    /** How long until the run ends if nothing changes. A ringing call has its own end, the core's ring window. */
    fun left(): Duration {
        val inputs = last
        if (inputs?.ringing == true) return Duration.INFINITE
        val untilGivenUp = times.giveUp - progressAt.elapsedNow()
        if (inputs == null || inputs.held || !wasLinked) return untilGivenUp
        return minOf(untilGivenUp, times.idle - changedAt.elapsedNow())
    }
}
