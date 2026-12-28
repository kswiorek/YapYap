package org.yapyap.routing.inbound

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlinx.coroutines.test.runTest
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.PacketType
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.SystemPayload
import org.yapyap.routing.router.InboundHandleResult
import org.yapyap.routing.router.KernelHarness
import org.yapyap.routing.router.RouterTransport
import org.yapyap.routing.router.testEnvelope
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.testfixtures.TestStores
import org.yapyap.testfixtures.epochSeconds

/**
 * R2.3 inbound hardening: a handler that throws on the first delivery clears its dedup
 * entry, so the retry is handled fresh — not replayed as a duplicate — and ACKed.
 */
class InboundDedupClearTest {

    private val localDevice = PeerId("dedup-local-device-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
    private val remoteDevice = PeerId("dedup-remote-device-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")
    private val remoteAccount = AccountId("dedup-remote-account")
    private val now = epochSeconds(10_000L)

    private val stores = TestStores()

    @AfterTest
    fun close() = stores.close()

    @Test
    fun throwingHandler_clearsDedup_retryIsHandledAndAcked() = runTest {
        val h = KernelHarness(
            FakeIdentities(
                localDevice,
                devices = mapOf(remoteAccount to listOf(remoteDevice)),
                torEndpoints = mapOf(remoteDevice to TorEndpoint("remote.onion", 80)),
            ),
            stores,
            clock = FakeClock(now),
        )
        var calls = 0
        val handler = InboundEnvelopeHandler {
            calls++
            if (calls == 1) throw IllegalStateException("boom")
            InboundHandleResult.Success()
        }
        val processor = h.inboundProcessor(mapOf(PacketType.MESSAGE to handler))
        val inbound = testEnvelope(remoteDevice, localDevice)

        assertFailsWith<IllegalStateException> { processor.handle(inbound, RouterTransport.TOR) }
        processor.handle(inbound, RouterTransport.TOR)
        assertEquals(2, calls, "the retry is handled fresh, not dropped as a duplicate")

        val acks = h.tor.sendsExcludingHeartbeat().filter { it.second.packetType == PacketType.SYSTEM }
        assertEquals(1, acks.size, "only the successful handling is ACKed")
        val ack = assertIs<SystemPayload.PacketAck>(SystemPayload.decode(acks.single().second.routingHeader))
        assertEquals(inbound.packetId, ack.packetId)
        assertEquals(PacketType.MESSAGE, ack.packetType)
    }
}
