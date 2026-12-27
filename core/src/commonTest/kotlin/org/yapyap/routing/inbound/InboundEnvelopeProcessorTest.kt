package org.yapyap.routing.inbound

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.PacketType
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.PacketNackReason
import org.yapyap.protocol.envelopes.SystemPayload
import org.yapyap.routing.router.InboundHandleResult
import org.yapyap.routing.router.KernelHarness
import org.yapyap.routing.router.RouterTransport
import org.yapyap.routing.router.UserTraffic
import org.yapyap.routing.router.testEnvelope
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.testfixtures.TestStores
import org.yapyap.testfixtures.epochSeconds

@OptIn(ExperimentalCoroutinesApi::class)
class InboundEnvelopeProcessorTest {

    private val localDevice = PeerId("later-local-device")
    private val remoteDevice = PeerId("later-remote-device")
    private val remoteAccount = AccountId("later-remote-account")
    private val now = epochSeconds(10_000L)

    private val stores = TestStores()

    @AfterTest
    fun close() = stores.close()

    private fun packet(type: PacketType) = testEnvelope(remoteDevice, localDevice, type)

    /** The processor with every packet handled as [result]: later, once [work] is done, unless it is given. */
    private inner class Rig(result: InboundHandleResult? = null) {
        val work = CompletableDeferred<InboundHandleResult>()
        private val h = KernelHarness(
            FakeIdentities(
                localDevice,
                devices = mapOf(remoteAccount to listOf(remoteDevice)),
                torEndpoints = mapOf(remoteDevice to TorEndpoint("remote.onion", 80)),
            ),
            stores,
            clock = FakeClock(now),
        )
        val userTraffic: UserTraffic get() = h.ctx.userTraffic
        val processor: InboundEnvelopeProcessor
        val inbound = packet(PacketType.MESSAGE)

        init {
            val handler = InboundEnvelopeHandler { result ?: InboundHandleResult.Later { work.await() } }
            processor = h.inboundProcessor(mapOf(PacketType.MESSAGE to handler, PacketType.SYSTEM to handler))
        }

        fun answers() = h.tor.sendsExcludingHeartbeat().map { SystemPayload.decode(it.second.routingHeader) }
    }

    @Test
    fun laterResult_isAnsweredWhenTheWorkEnds_andARepeatMeanwhileIsNot() = runTest {
        val r = Rig()
        r.processor.startDispositions(backgroundScope)

        // Returns although the work isn't done.
        r.processor.handle(r.inbound, RouterTransport.TOR)
        r.processor.handle(r.inbound, RouterTransport.TOR)
        runCurrent()
        assertTrue(r.answers().isEmpty(), "${r.answers()}")

        r.work.complete(InboundHandleResult.Rejected(PacketNackReason.UNAVAILABLE))
        runCurrent()
        assertEquals(PacketNackReason.UNAVAILABLE, assertIs<SystemPayload.PacketNack>(r.answers().single()).reason)

        r.processor.handle(r.inbound, RouterTransport.TOR)
        runCurrent()
        assertEquals(2, r.answers().size, "a repeat after the answer is answered the same")
        assertIs<SystemPayload.PacketNack>(r.answers().last())
    }

    @Test
    fun laterResult_stoppedBeforeTheAnswer_aRepeatIsHandledAfresh() = runTest {
        val r = Rig()
        r.processor.startDispositions(backgroundScope)
        r.processor.handle(r.inbound, RouterTransport.TOR)
        runCurrent()

        r.processor.stopDispositions()?.join()
        r.processor.startDispositions(backgroundScope)
        r.work.complete(InboundHandleResult.Rejected(PacketNackReason.UNAVAILABLE))
        r.processor.handle(r.inbound, RouterTransport.TOR)
        runCurrent()

        assertIs<SystemPayload.PacketNack>(r.answers().single(), "not acknowledged as a repeat")
    }

    @Test
    fun handle_messageCountsAsTraffic_aSystemPacketDoesNot() = runTest {
        val r = Rig(InboundHandleResult.Success())

        r.processor.handle(packet(PacketType.SYSTEM), RouterTransport.TOR)
        assertNull(r.userTraffic.lastAt.value)

        r.processor.handle(r.inbound, RouterTransport.TOR)
        assertEquals(now, r.userTraffic.lastAt.value)
    }

    @Test
    fun handle_rejectedMessage_doesNotCountAsTraffic() = runTest {
        val r = Rig(InboundHandleResult.Rejected(PacketNackReason.DECLINED))

        r.processor.handle(r.inbound, RouterTransport.TOR)

        assertNull(r.userTraffic.lastAt.value)
    }
}
