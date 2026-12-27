package org.yapyap.transport.webrtc

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import org.yapyap.protocol.PeerId
import org.yapyap.transport.testEnvelope
import org.yapyap.transport.webrtc.transport.WebRtcTransport
import org.yapyap.transport.webrtc.types.WebRtcEnvelopeFrame
import org.yapyap.transport.webrtc.types.WebRtcFileChannelEvent
import org.yapyap.transport.webrtc.types.WebRtcFileFrame
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Per-fetch file channels are backend-minted `FileChannelId` handles carrying raw [WebRtcFileFrame]
 * frames on their own flow and buffer. Ordering and reliability are the backend's (see
 * `FileChannelInboxTest`); this covers the transport's delegation, routing and isolation.
 */
class FileChannelTransportTest {

    private val self = PeerId("file-self-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
    private val peer = PeerId("file-peer-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")

    /** An envelope from [peer] reaches the transport's envelope flow. */
    private suspend fun assertEnvelopeArrives(
        transport: WebRtcTransport,
        backend: RecordingWebRtcBackend,
    ) = coroutineScope {
        val envelope = testEnvelope(source = peer, target = self)
        val inbound = async(start = CoroutineStart.UNDISPATCHED) { transport.incomingEnvelopes.first() }
        assertTrue(backend.tryEmitEnvelopeFrame(WebRtcEnvelopeFrame(peer, envelope.encode())))
        assertEquals(envelope.packetId, inbound.await().envelope.packetId)
    }

    @Test
    fun twoFileChannels_streamWithoutStarvingEnvelopeChannel() = webRtcTransportTest(self) { transport, backend ->
        backend.simulateEnvelopeChannelOpen(peer)
        val channel1 = transport.openFileChannel(peer)
        val channel2 = transport.openFileChannel(peer)
        assertEquals(listOf(peer, peer), backend.openFileChannelCalls)

        // Two file frames on different channels both land.
        val frames = async(start = CoroutineStart.UNDISPATCHED) { transport.incomingFileFrames.take(2).toList() }
        assertTrue(backend.tryEmitFileFrame(WebRtcFileFrame(channel1, byteArrayOf(1, 2))))
        assertTrue(backend.tryEmitFileFrame(WebRtcFileFrame(channel2, byteArrayOf(3, 4))))
        assertEquals(setOf(channel1, channel2), frames.await().map { it.channel }.toSet())

        // Envelope channel still flows alongside file channels.
        assertEnvelopeArrives(transport, backend)
    }

    @Test
    fun fileChannels_openReturnsDistinctHandlesAndRoutesByChannel() = webRtcTransportTest(self) { transport, backend ->
        // Reliability is backend-enforced (ordered=true whatever the shared config says);
        // here we verify the transport delegates opens and routes sends by handle.
        val channel1 = transport.openFileChannel(peer)
        val channel2 = transport.openFileChannel(peer)
        assertNotEquals(channel1, channel2)
        assertEquals(listOf(peer, peer), backend.openFileChannelCalls)

        val payload1 = byteArrayOf(1, 2, 3)
        val payload2 = byteArrayOf(4, 5, 6)
        transport.sendFileFrame(channel1, payload1)
        transport.sendFileFrame(channel2, payload2)
        assertEquals(2, backend.sendFileFrameCalls.size)
        assertEquals(channel1, backend.sendFileFrameCalls[0].first)
        assertTrue(payload1.contentEquals(backend.sendFileFrameCalls[0].second))
        assertEquals(channel2, backend.sendFileFrameCalls[1].first)
        assertTrue(payload2.contentEquals(backend.sendFileFrameCalls[1].second))
    }

    @Test
    fun fileChannels_closeWhenSessionEnds() = webRtcTransportTest(self) { transport, backend ->
        val removed = async(start = CoroutineStart.UNDISPATCHED) {
            transport.fileChannelEvents.filterIsInstance<WebRtcFileChannelEvent.Removed>().take(2).toList()
        }
        val channel1 = transport.openFileChannel(peer)
        val channel2 = transport.openFileChannel(peer)

        // Closing the session drops both file channels (one Removed per channel).
        backend.closeSession(peer)

        assertEquals(setOf(channel1, channel2), removed.await().map { it.channel }.toSet())
    }

    @Test
    fun stalledFileConsumer_doesNotDelayEnvelopes() = webRtcTransportTest(self) { transport, backend ->
        backend.simulateEnvelopeChannelOpen(peer)
        val channel = transport.openFileChannel(peer)

        // A file consumer that takes one frame and then never returns: the transport's file
        // collector backs up behind it until the backend's file buffer is full.
        val stalledAt = CompletableDeferred<Unit>()
        val stalled = launch(start = CoroutineStart.UNDISPATCHED) {
            transport.incomingFileFrames.collect {
                stalledAt.complete(Unit)
                awaitCancellation()
            }
        }
        var refused = 0
        repeat(2_000) { i ->
            if (!backend.tryEmitFileFrame(WebRtcFileFrame(channel, byteArrayOf(i.toByte())))) refused++
        }
        stalledAt.await()
        assertTrue(refused > 0, "the file path must really be backed up")

        // Envelopes ride a separate flow and must still arrive promptly.
        assertEnvelopeArrives(transport, backend)
        stalled.cancel()
    }
}
