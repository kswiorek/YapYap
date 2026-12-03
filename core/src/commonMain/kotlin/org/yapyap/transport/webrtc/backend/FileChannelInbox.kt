package org.yapyap.transport.webrtc.backend

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.yapyap.transport.webrtc.types.FileChannelId
import org.yapyap.transport.webrtc.types.WebRtcFileFrame
import kotlin.time.Duration.Companion.milliseconds

/**
 * Inbound side of the backend's file channels (design §6.6): one queue per channel, drained by one
 * coroutine, so the frames of a channel are emitted in the order its data channel received them, with
 * no launch per message. [deliver] and [bufferedAmountChanged] may be called from any thread.
 *
 * [close] lets the drainer flush what the channel already received before it reports the channel
 * gone, so a frame sent right before a close (a DECLINED, an ABORT) is never dropped.
 * Queues are unbounded: the fetch's credit window bounds what a well-behaved holder sends, and the
 * requester closes a channel whose holder overruns it.
 */
internal class FileChannelInbox(
    private val scope: CoroutineScope,
    private val emitFrame: suspend (WebRtcFileFrame) -> Unit,
) {
    private class Inbound(val queue: Channel<ByteArray>, val buffered: MutableStateFlow<Long>)

    // Copy-on-write map: few channels, rare opens and closes, a read per frame.
    private val channels = MutableStateFlow<Map<FileChannelId, Inbound>>(emptyMap())

    /**
     * Start receiving on [id]. [onDrained] runs once the channel is closed and every frame it
     * received has been emitted.
     */
    fun open(id: FileChannelId, onDrained: () -> Unit) {
        val inbound = Inbound(Channel(Channel.UNLIMITED), MutableStateFlow(0L))
        var added = false
        channels.update { current ->
            added = id !in current
            if (added) current + (id to inbound) else current
        }
        if (!added) return
        scope.launch {
            try {
                for (payload in inbound.queue) emitFrame(WebRtcFileFrame(id, payload))
            } finally {
                onDrained()
            }
        }
    }

    /** One message from [id]'s data channel. A frame for a channel already closed is dropped. */
    fun deliver(id: FileChannelId, payload: ByteArray): Boolean =
        channels.value[id]?.queue?.trySend(payload)?.isSuccess ?: false

    /** The channel's low-threshold event: wakes the waiters whose threshold [amount] satisfies. */
    fun bufferedAmountChanged(id: FileChannelId, amount: Long) {
        channels.value[id]?.buffered?.value = amount
    }

    /**
     * Suspends until [id]'s buffered amount is at or below [threshold], or the channel closes.
     * [liveAmount] reads the channel's current amount (null once the channel is gone). The
     * data channel's low-threshold event reports only decreases, and only when the amount crosses
     * the threshold, so a value read before an event can be stale: the wait wakes on every event
     * and also re-reads the live amount every [RECHECK], so a drain that happened between our read and our wait is
     * never missed.
     */
    suspend fun awaitBufferedBelow(id: FileChannelId, threshold: Long, liveAmount: suspend () -> Long?) {
        val inbound = channels.value[id] ?: return
        while (true) {
            val live = liveAmount() ?: return
            if (live <= threshold) return
            // Seed the flow with the fresh read, so only a later low-threshold event (or close) can wake us.
            inbound.buffered.compareAndSet(inbound.buffered.value.takeIf { it != CLOSED } ?: return, live)
            val woke = withTimeoutOrNull(RECHECK) {
                inbound.buffered.first { it == CLOSED || it <= threshold }
            }
            if (woke != null) return
        }
    }

    /** Stops [id]: no new frames are accepted, queued ones still go out, waiters wake. */
    fun close(id: FileChannelId) {
        val inbound = channels.getAndUpdate { it - id }[id] ?: return
        inbound.queue.close()
        inbound.buffered.value = CLOSED
    }

    /** Closes every channel (backend stop). */
    fun closeAll() {
        for (id in channels.value.keys) close(id)
    }

    fun isOpen(id: FileChannelId): Boolean = id in channels.value

    private companion object {
        /** Buffered-amount sentinel for a closed channel: every waiter returns. */
        const val CLOSED = -1L

        /** How often a backpressure wait re-reads the live amount between events. */
        val RECHECK = 250.milliseconds
    }
}
