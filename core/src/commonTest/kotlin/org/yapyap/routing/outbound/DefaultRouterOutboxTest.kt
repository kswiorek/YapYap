package org.yapyap.routing.outbound

import org.yapyap.protection.sampleTextPayload
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.PacketNackReason
import org.yapyap.routing.router.Audience
import org.yapyap.routing.router.RouterConfig
import org.yapyap.routing.router.RouterHarness
import org.yapyap.routing.router.dispositionOf
import org.yapyap.routing.router.routerTest
import org.yapyap.routing.router.testEnvelope
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.testfixtures.TestStores
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.transport.tor.RecordingTorTransport
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds

class DefaultRouterOutboxTest {

    private val localPeer = PeerId("outboxlocalpeeraaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
    private val remotePeer = PeerId("outboxremotepeerbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")
    private val remoteTor = TorEndpoint("remote.onion", 80)
    private val account = AccountId("outbox-account")
    private val now = epochSeconds(10_000)

    private fun harness(stores: TestStores) = RouterHarness(
        FakeIdentities(
            localDeviceId = localPeer,
            devices = mapOf(account to listOf(remotePeer)),
            torEndpoints = mapOf(remotePeer to remoteTor),
        ),
        stores,
        tor = RecordingTorTransport(TorEndpoint("self.onion", 80)),
        config = RouterConfig(retryLoopMaxIdlePoll = 1.seconds),
    )

    @Test
    fun sendMessage_enqueuesDueNowAndLoopDispatches() = routerTest { stores ->
        val h = harness(stores)
        h.running {
            h.router.messages.sendMessage(account, sampleTextPayload(), Audience.USERS)
            // Single dispatch path: the row is due immediately and the loop dispatches it.
            val sent = h.tor.awaitSends(1).single().second
            h.outbox.awaitAttempts(1)

            val packetId = h.outbox.enqueued.single().packetId
            assertEquals(packetId, sent.packetId)
            // Dispatched by the loop: the next attempt is one retry delay out.
            assertEquals(now + RouterConfig().torRetryDelay, h.outbox.row(packetId)?.nextRetryAt)
        }
    }

    @Test
    fun inboundPacketAck_removesFromOutbox() = routerTest { stores ->
        assertDispositionRemovesTheRow(stores, nack = null)
    }

    @Test
    fun inboundExpiredNack_removesFromOutbox() = routerTest { stores ->
        assertDispositionRemovesTheRow(stores, nack = PacketNackReason.EXPIRED)
    }

    private suspend fun assertDispositionRemovesTheRow(stores: TestStores, nack: PacketNackReason?) {
        val h = harness(stores)
        h.running {
            h.router.messages.sendMessage(account, sampleTextPayload(), Audience.USERS)
            val sent = h.outbox.enqueued.single()

            h.tor.tryEmitIncoming(dispositionOf(sent, from = remoteTor, nack = nack))
            h.outbox.awaitRemoved(sent.packetId)

            assertNull(h.outbox.row(sent.packetId))
            assertEquals(listOf(sent.packetId), h.outbox.removeCalls)
        }
    }

    @Test
    fun dueOutboxEntries_areRedispatchedOnRouterStart() = routerTest { stores ->
        val h = harness(stores)
        val envelopes = List(2) { testEnvelope(localPeer, remotePeer) }
        envelopes.forEach { h.outbox.enqueue(it, nextRetryAt = now) }

        h.running {
            val sent = h.tor.awaitSends(2)

            assertEquals(2, sent.size)
            assertEquals(envelopes.map { it.packetId }.toSet(), sent.map { it.second.packetId }.toSet())
        }
    }
}
