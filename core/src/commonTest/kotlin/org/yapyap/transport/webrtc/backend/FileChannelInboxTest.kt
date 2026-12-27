@file:OptIn(ExperimentalCoroutinesApi::class)

package org.yapyap.transport.webrtc.backend

import io.ktor.client.webrtc.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.yapyap.protocol.PeerId
import org.yapyap.transport.webrtc.types.FileChannelId
import org.yapyap.transport.webrtc.types.WebRtcFileFrame
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The backend's file-channel inbound layer ([FileChannelInbox]) and channel parameters
 * ([envelopeChannel], [fileChannel]), driven the way the data channel's receive drives them: from concurrent coroutines on a
 * multi-threaded dispatcher, with a consumer that suspends at random.
 */
class FileChannelInboxTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val peer = PeerId("inbox-peer-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")

    @AfterTest
    fun tearDown() = scope.cancel()

    private fun channel(i: Int) = FileChannelId(peer, "yapyap-file-$i")

    private fun frame(i: Int): ByteArray =
        byteArrayOf((i ushr 24).toByte(), (i ushr 16).toByte(), (i ushr 8).toByte(), i.toByte())

    private fun indexOf(frame: WebRtcFileFrame): Int =
        frame.payload.fold(0) { acc, b -> (acc shl 8) or (b.toInt() and 0xFF) }

    @Test
    fun framesOfEachChannel_areEmittedInCallbackOrder_acrossThreads() = runBlocking {
        val channels = 4
        val perChannel = 10_000
        val seen = List(channels) { mutableListOf<Int>() }
        val inbox = FileChannelInbox(scope, MutableStateFlow(WebRtcBackendConfig())) { frame ->
            // A consumer that suspends at random: a launch per message would reorder here.
            if (Random.nextInt(8) == 0) yield()
            seen[frame.channel.label.substringAfterLast('-').toInt()] += indexOf(frame)
        }
        val drained = List(channels) { CompletableDeferred<Unit>() }
        repeat(channels) { c -> inbox.open(channel(c)) { drained[c].complete(Unit) } }
        // One callback coroutine per channel, all running at once on the multi-threaded dispatcher.
        val start = CompletableDeferred<Unit>()
        val producers = List(channels) { c ->
            scope.async {
                start.await()
                repeat(perChannel) { i -> check(inbox.deliver(channel(c), frame(i))) }
                inbox.close(channel(c))
            }
        }
        start.complete(Unit)
        producers.awaitAll()
        withTimeout(30.seconds) { drained.forEach { it.await() } }
        repeat(channels) { c -> assertEquals(List(perChannel) { it }, seen[c].toList(), "channel $c order") }
    }

    @Test
    fun close_flushesFramesAlreadyReceived_beforeReportingTheChannelGone() = runTest {
        val emitted = mutableListOf<Int>()
        val release = CompletableDeferred<Unit>()
        val inbox = FileChannelInbox(backgroundScope, MutableStateFlow(WebRtcBackendConfig())) { frame ->
            release.await()
            emitted += indexOf(frame)
        }
        var emittedAtDrain = -1
        inbox.open(channel(0)) { emittedAtDrain = emitted.size }
        repeat(100) { inbox.deliver(channel(0), frame(it)) }
        // The last frame (a DECLINED, say) is followed at once by the close.
        inbox.close(channel(0))
        assertFalse(inbox.deliver(channel(0), frame(100)), "a frame after the close is dropped")
        release.complete(Unit)
        runCurrent()
        assertEquals(List(100) { it }, emitted.toList())
        assertEquals(100, emittedAtDrain, "Removed follows the last queued frame")
    }

    @Test
    fun awaitBufferedBelow_wakesOnTheCallback_andOnClose() = runTest {
        val inbox = FileChannelInbox(backgroundScope, MutableStateFlow(WebRtcBackendConfig())) { }
        inbox.open(channel(0)) { }
        inbox.open(channel(1)) { }
        var live0 = 500L

        inbox.awaitBufferedBelow(channel(0), threshold = 1_000) { live0 }

        live0 = 4_000
        val waiting = backgroundScope.async { inbox.awaitBufferedBelow(channel(0), threshold = 1_000) { live0 } }
        runCurrent()
        live0 = 2_000
        inbox.bufferedAmountChanged(channel(0), 2_000)
        runCurrent()
        assertFalse(waiting.isCompleted, "still above the threshold")
        live0 = 900
        inbox.bufferedAmountChanged(channel(0), 900)
        runCurrent()
        assertTrue(waiting.isCompleted)

        val closing = backgroundScope.async { inbox.awaitBufferedBelow(channel(1), threshold = 1_000) { 4_000 } }
        runCurrent()
        assertFalse(closing.isCompleted)
        inbox.close(channel(1))
        runCurrent()
        assertTrue(closing.isCompleted)
        // A closed channel never parks a waiter.
        inbox.awaitBufferedBelow(channel(1), threshold = 0) { 4_000 }
        assertEquals(0, testScheduler.currentTime, "none of them waited for a re-read")
    }

    @Test
    fun awaitBufferedBelow_seesADrainNoCallbackReported() = runTest {
        val config = WebRtcBackendConfig()
        val inbox = FileChannelInbox(backgroundScope, MutableStateFlow(config)) { }
        inbox.open(channel(0)) { }
        // The buffer drains between the sender's read and its wait, and the low-threshold event (which
        // fires only when the amount crosses its low threshold) never comes: the re-read wakes it.
        var live = 4_000L
        val waiting = backgroundScope.async { inbox.awaitBufferedBelow(channel(0), threshold = 1_000) { live } }
        runCurrent()
        live = 0
        advanceTimeBy(config.bufferedAmountRecheck)
        runCurrent()
        assertTrue(waiting.isCompleted)
    }

    @Test
    fun reliableChannel_isOrderedWithNoLossLimit() {
        val options = WebRtcDataChannelOptions().apply { reliableChannel() }
        assertTrue(options.ordered)
        assertEquals(null, options.maxRetransmits, "no retransmit limit")
        assertEquals(null, options.maxPacketLifeTime, "no lifetime limit")
    }
}
