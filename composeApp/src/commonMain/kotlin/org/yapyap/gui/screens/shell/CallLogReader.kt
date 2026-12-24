package org.yapyap.gui.screens.shell

import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.envelopes.CallChange
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * A logged call as a whole. [duration] is null while it is [ongoing], and when no one's leave was logged
 * (every participant crashed): it ended, but when is unknown. [missed]: it ended and this account never
 * joined it.
 */
data class CallLogSummary(
    val duration: Duration?,
    val ongoing: Boolean,
    val missed: Boolean,
)

/**
 * Reads a room's call log nodes into its calls (docs/modules/av/design.md §6.2–§6.3), one line each in the timeline.
 * It is history for the user, not state: every node is one device's own join or leave.
 *
 * - A call opens at a `Joined(first)` and closes at the next `Left(last)` or the next `Joined(first)`,
 *   whichever comes first. A `Joined(first)` within [START_TIE] of the opening one is a second device
 *   starting at the same moment: it joins the call instead of opening another.
 * - A call lasted until its latest logged leave (the closing `Left(last)` when there is one), or for an
 *   unknown time when none was logged.
 * - The last call is `ongoing` while it is not closed and the room has a live call; otherwise it has ended.
 *   A call is missed when it ended and this account wrote no join in it.
 * - Nodes outside any call (a leave logged after the call closed, a join whose opener is missing) belong
 *   to none.
 */
object CallLogReader {
    /** How close two `Joined(first)` nodes must be to count as one call started from two devices at once. */
    val START_TIE: Duration = 10.seconds

    /**
     * The calls in [nodes] (a room's call log in display order), keyed by the node that opened each.
     * [live]: the room has a call in presence right now.
     */
    fun read(nodes: List<MessageDisplayItem.Call>, local: AccountId?, live: Boolean): Map<MessageId, CallLogSummary> {
        val calls = LinkedHashMap<MessageId, CallLogSummary>()
        var open: OpenCall? = null

        fun close(call: OpenCall, ongoing: Boolean) {
            val duration = if (ongoing) null else call.lastLeftAt?.let {
                (it - call.opener.timestamp).coerceAtLeast(Duration.ZERO)
            }
            calls[call.opener.messageId] =
                CallLogSummary(duration = duration, ongoing = ongoing, missed = !ongoing && !call.localJoined)
        }

        for (node in nodes) {
            val current = open
            if (node.change == CallChange.JOINED && node.boundary &&
                (current == null || node.timestamp - current.opener.timestamp > START_TIE)
            ) {
                if (current != null) close(current, ongoing = false)
                open = OpenCall(node).also { it.joined(node, local) }
                continue
            }
            if (current == null) continue
            when (node.change) {
                CallChange.JOINED -> current.joined(node, local)
                CallChange.LEFT -> {
                    current.lastLeftAt = node.timestamp
                    if (node.boundary) {
                        close(current, ongoing = false)
                        open = null
                    }
                }
            }
        }
        open?.let { close(it, ongoing = live) }
        return calls
    }

    /** A call still open while reading: whether we joined it, and its latest leave. */
    private class OpenCall(val opener: MessageDisplayItem.Call) {
        var localJoined = false
            private set
        var lastLeftAt: Instant? = null

        fun joined(node: MessageDisplayItem.Call, local: AccountId?) {
            if (node.accountId == local) localJoined = true
        }
    }
}
