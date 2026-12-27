package org.yapyap.routing.outbound

import kotlinx.coroutines.test.runTest
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PacketType
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.TransferId
import org.yapyap.routing.router.KernelHarness
import org.yapyap.routing.router.RouterConfig
import org.yapyap.routing.router.testEnvelope
import org.yapyap.routing.store.OutboxTag
import org.yapyap.routing.store.RetryClass
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.testfixtures.TestStores
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

/**
 * Outbox behavior (design §6.2): non-FILE rows are claimed before FILE rows,
 * FILE rows retry at a flat delay outside the message budgets, and a due pass loads
 * blobs only for rows it claims.
 */
class FileOutboxProcessorTest {

    private val localPeer = PeerId("fileoutboxlocalaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
    private val remotePeer = PeerId("fileoutboxremotepeerbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")

    private val now = epochSeconds(10_000)
    private val stores = TestStores()

    @AfterTest
    fun close() = stores.close()

    private fun harness(routerConfig: RouterConfig = RouterConfig(), stores: TestStores = this.stores) = KernelHarness(
        FakeIdentities(localDeviceId = localPeer, torEndpoints = mapOf(remotePeer to TorEndpoint("peer.onion", 443))),
        stores,
        clock = FakeClock(now),
        config = routerConfig,
    )

    private suspend fun KernelHarness.enqueueChunk(): Uuid {
        val chunk = testEnvelope(localPeer, remotePeer, PacketType.FILE, routingHeader = ByteArray(16) { 7 })
        outbox.enqueue(
            chunk,
            nextRetryAt = now,
            tag = OutboxTag.FileTransfer(TransferId(chunk.packetId)),
            retryClass = RetryClass.FLAT,
        )
        return chunk.packetId
    }

    @Test
    fun processDue_messagesGoOutBeforeFileChunks() = runTest {
        val h = harness()
        // The chunks are queued first: the message still goes out ahead of them.
        repeat(3) { h.enqueueChunk() }
        h.outbox.enqueue(
            testEnvelope(localPeer, remotePeer),
            nextRetryAt = now,
            tag = OutboxTag.Message(MessageId(Uuid.random())),
        )

        h.processor.processDue()

        // Per-target cap is 2: the message plus the first chunk go out.
        assertEquals(listOf(PacketType.MESSAGE, PacketType.FILE), h.tor.sends.map { it.second.packetType })
    }

    @Test
    fun fileChunk_retriesAtFlatDelay_outsideMessageBudgets() = runTest {
        // The default delay and a configured one: the row follows the setting.
        for (delay in listOf(RouterConfig().fileChunkRetryDelay, 11.seconds)) {
            TestStores().use { stores ->
                val h = harness(RouterConfig(fileChunkRetryDelay = delay), stores)
                val chunkId = h.enqueueChunk()
                // Burn past the message fast-retry budget: FILE rows must not fall back to standby.
                repeat(5) { h.outbox.recordAttempt(chunkId, now, now) }

                h.processor.processDue()

                assertEquals(now + delay, h.outbox.row(chunkId)?.nextRetryAt, "fileChunkRetryDelay=$delay")
            }
        }
    }

    @Test
    fun duePass_loadsNoBlobsForRowsItDoesNotClaim() = runTest {
        val h = harness()
        repeat(5) { h.enqueueChunk() }

        h.processor.processDue()

        // Per-target cap 2: exactly the two dispatched rows load their envelopes.
        assertEquals(2, h.tor.sends.size)
        assertEquals(2, h.outbox.getByPacketIdCalls.size)
    }
}
