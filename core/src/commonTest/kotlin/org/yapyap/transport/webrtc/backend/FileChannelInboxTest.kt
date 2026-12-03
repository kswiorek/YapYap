package org.yapyap.transport.webrtc.backend

import io.ktor.client.webrtc.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.yapyap.protocol.PeerId
import org.yapyap.transport.webrtc.types.FileChannelId
import org.yapyap.transport.webrtc.types.WebRtcDataType
import org.yapyap.transport.webrtc.types.WebRtcFileFrame
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The backend's file-channel inbound layer ([FileChannelInbox]) and channel parameters
 * ([applyKind]), driven the way the native callbacks drive them: from concurrent coroutines on a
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

    private fun optionsFor(config: WebRtcBackendConfig, type: WebRtcDataType) =
        WebRtcDataChannelOptions().apply { applyKind(config, type) }

    @Test
    fun framesOfEachChannel_areEmittedInCallbackOrder_acrossThreads() = runBlocking {
        val channels = 4
        val perChannel = 10_000
        val seen = List(channels) { mutableListOf<Int>() }
        val inbox = FileChannelInbox(scope) { frame ->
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
    fun close_flushesFramesAlreadyReceived_beforeReportingTheChannelGone() = runBlocking {
        val emitted = mutableListOf<Int>()
        val release = CompletableDeferred<Unit>()
        val inbox = FileChannelInbox(scope) { frame ->
            release.await()
            emitted += indexOf(frame)
        }
        var emittedAtDrain = -1
        val drained = CompletableDeferred<Unit>()
        inbox.open(channel(0)) {
            emittedAtDrain = emitted.size
            drained.complete(Unit)
        }
        repeat(100) { inbox.deliver(channel(0), frame(it)) }
        // The last frame (a DECLINED, say) is followed at once by the close.
        inbox.close(channel(0))
        assertFalse(inbox.deliver(channel(0), frame(100)), "a frame after the close is dropped")
        release.complete(Unit)
        withTimeout(10.seconds) { drained.await() }
        assertEquals(List(100) { it }, emitted.toList())
        assertEquals(100, emittedAtDrain, "Removed follows the last queued frame")
    }

    @Test
    fun awaitBufferedBelow_wakesOnTheCallback_andOnClose() = runBlocking {
        val inbox = FileChannelInbox(scope) { }
        inbox.open(channel(0)) { }
        inbox.open(channel(1)) { }
        val live0 = MutableStateFlow(500L)

        withTimeout(5.seconds) { inbox.awaitBufferedBelow(channel(0), threshold = 1_000) { live0.value } }

        live0.value = 4_000
        val waiting = async(Dispatchers.Default) {
            inbox.awaitBufferedBelow(channel(0), threshold = 1_000) { live0.value }
        }
        delay(50.milliseconds)
        live0.value = 2_000
        inbox.bufferedAmountChanged(channel(0), 2_000)
        delay(50.milliseconds)
        assertFalse(waiting.isCompleted, "still above the threshold")
        async(Dispatchers.Default) {
            live0.value = 900
            inbox.bufferedAmountChanged(channel(0), 900)
        }.await()
        withTimeout(5.seconds) { waiting.await() }

        val closing = async(Dispatchers.Default) {
            inbox.awaitBufferedBelow(channel(1), threshold = 1_000) { 4_000 }
        }
        delay(50.milliseconds)
        inbox.close(channel(1))
        withTimeout(5.seconds) { closing.await() }
        // A closed channel never parks a waiter.
        withTimeout(5.seconds) { inbox.awaitBufferedBelow(channel(1), threshold = 0) { 4_000 } }
    }

    @Test
    fun awaitBufferedBelow_seesADrainNoCallbackReported() = runBlocking {
        val inbox = FileChannelInbox(scope) { }
        inbox.open(channel(0)) { }
        // The buffer drains between the sender's read and its wait, and the native callback (which
        // fires only when the amount crosses its low threshold) never comes: the re-read wakes it.
        val live = MutableStateFlow(4_000L)
        val waiting = async(Dispatchers.Default) {
            inbox.awaitBufferedBelow(channel(0), threshold = 1_000) { live.value }
        }
        delay(50.milliseconds)
        live.value = 0
        withTimeout(5.seconds) { waiting.await() }
    }

    @Test
    fun fileChannels_areReliable_underAnUnreliableSharedConfig() {
        val unreliable = WebRtcBackendConfig(orderedDataChannel = false, maxRetransmits = 0)

        val file = optionsFor(unreliable, WebRtcDataType.FILE_DATA)
        assertTrue(file.ordered)
        assertEquals(null, file.maxRetransmits, "no retransmit limit")
        assertEquals(null, file.maxPacketLifeTime, "no lifetime limit")

        // The same config does reach the envelope channel: the file channel ignores it on purpose.
        val envelope = optionsFor(unreliable, WebRtcDataType.ENVELOPE_BINARY)
        assertFalse(envelope.ordered)
        assertEquals(0, envelope.maxRetransmits)
    }

    @Test
    fun config_rejectsBothRetransmitAndLifetimeLimits() {
        assertFailsWith<IllegalArgumentException> { WebRtcBackendConfig(maxRetransmits = 0, maxPacketLifeTimeMs = 100) }
    }
}
