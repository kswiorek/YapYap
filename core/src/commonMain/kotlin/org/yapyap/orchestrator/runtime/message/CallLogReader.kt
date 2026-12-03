package org.yapyap.orchestrator.runtime.message

import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.CallChange
import org.yapyap.protocol.envelopes.DagPayload
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Reads a room's `Call` nodes into call log lines (docs/av/design.md §6.2–§6.3). It is history for the
 * user, not state: every node is one device's own join or leave, and the lines are what can be told from
 * them.
 *
 * - A call opens at a `Joined(first)` and closes at the next `Left(last)` or the next `Joined(first)`,
 *   whichever comes first. A `Joined(first)` within [START_TIE] of the opening one is a second device
 *   starting at the same moment: it joins the call instead of opening another.
 * - An account's devices are grouped: its first device's join is its "joined" line, its last device's
 *   leave its "left" line; the joins and leaves in between have no line.
 * - A call closed by a `Left(last)` lasted until it; one closed otherwise lasted until its latest logged
 *   leave, or for an unknown time when none was logged.
 * - The last call is [MessageDisplayItem.Call.call]'s `ongoing` while it is not closed and the room has a
 *   live call; otherwise it has ended. A call is missed when it ended and this account wrote no join in it.
 * - Nodes outside any call (a leave logged after the call closed, a join whose opener is missing) get a
 *   plain line.
 */
internal object CallLogReader {
    /** How close two `Joined(first)` nodes must be to count as one call started from two devices at once. */
    val START_TIE: Duration = 10.seconds

    /**
     * Lines for [nodes] (a room's `Call` nodes in display order) by message id; a node with no line is absent.
     * [live]: the room has a call in presence right now.
     */
    fun read(nodes: List<DagPayload.Call>, local: AccountId, live: Boolean): Map<MessageId, MessageDisplayItem.Call> {
        val lines = LinkedHashMap<MessageId, MessageDisplayItem.Call>()
        var open: OpenCall? = null

        fun close(call: OpenCall, end: Instant?, ongoing: Boolean) {
            val opener = lines.getValue(call.opener.messageId)
            val duration = if (ongoing) null else (end ?: call.lastLeftAt)?.let {
                (it - call.opener.createdAt).coerceAtLeast(Duration.ZERO)
            }
            lines[opener.messageId] = opener.copy(
                call = CallLogSummary(duration = duration, ongoing = ongoing, missed = !ongoing && !call.localJoined),
            )
        }

        for (node in nodes) {
            val current = open
            if (node.change == CallChange.JOINED && node.boundary &&
                (current == null || node.createdAt - current.opener.createdAt > START_TIE)
            ) {
                if (current != null) close(current, end = null, ongoing = false)
                val call = OpenCall(node)
                open = call
                call.join(node, local)
                lines[node.messageId] = node.line(startsCall = true, endsCall = false)
                continue
            }
            if (current == null) {
                lines[node.messageId] = node.line(startsCall = false, endsCall = false)
                continue
            }
            when (node.change) {
                CallChange.JOINED -> if (current.join(node, local)) {
                    lines[node.messageId] = node.line(startsCall = false, endsCall = false)
                }

                CallChange.LEFT -> {
                    val accountLeft = current.leave(node)
                    if (node.boundary) {
                        lines[node.messageId] = node.line(startsCall = false, endsCall = true)
                        close(current, end = node.createdAt, ongoing = false)
                        open = null
                    } else if (accountLeft) {
                        lines[node.messageId] = node.line(startsCall = false, endsCall = false)
                    }
                }
            }
        }
        open?.let { close(it, end = null, ongoing = live) }
        return lines
    }

    /** A call still open while reading: who is in it per account, whether we joined, its latest leave. */
    private class OpenCall(val opener: DagPayload.Call) {
        private val devicesIn = mutableMapOf<AccountId, MutableSet<PeerId>>()
        var localJoined = false
            private set
        var lastLeftAt: Instant? = null
            private set

        /** True when this join is the account's first device in the call. */
        fun join(node: DagPayload.Call, local: AccountId): Boolean {
            if (node.senderAccountId == local) localJoined = true
            val devices = devicesIn.getOrPut(node.senderAccountId) { mutableSetOf() }
            val first = devices.isEmpty()
            devices += node.authorDeviceId
            return first
        }

        /** True when this leave takes the account's last device (or one never seen joining) out of the call. */
        fun leave(node: DagPayload.Call): Boolean {
            lastLeftAt = node.createdAt
            val devices = devicesIn[node.senderAccountId] ?: return true
            devices -= node.authorDeviceId
            return devices.isEmpty()
        }
    }

    private fun DagPayload.Call.line(startsCall: Boolean, endsCall: Boolean) = MessageDisplayItem.Call(
        messageId = messageId,
        accountId = senderAccountId,
        timestamp = createdAt,
        change = when (change) {
            CallChange.JOINED -> CallLogChange.JOINED
            CallChange.LEFT -> CallLogChange.LEFT
        },
        startsCall = startsCall,
        endsCall = endsCall,
        call = null,
    )
}
