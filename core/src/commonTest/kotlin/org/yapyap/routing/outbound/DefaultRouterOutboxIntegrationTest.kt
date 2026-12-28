package org.yapyap.routing.outbound

import org.yapyap.persistence.FixtureAccountId
import org.yapyap.persistence.FixtureDevicePeerId
import org.yapyap.persistence.FixtureRemotePeerId
import org.yapyap.persistence.FixtureTorEndpoint
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.routing.router.Audience
import org.yapyap.routing.router.RouterConfig
import org.yapyap.routing.router.RouterEnvironment
import org.yapyap.routing.router.RouterHarness
import org.yapyap.routing.router.dispositionOf
import org.yapyap.routing.router.routerTest
import org.yapyap.routing.router.testEnvelope
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.transport.tor.RecordingTorTransport
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

class DefaultRouterOutboxIntegrationTest {

    private val localPeer = FixtureDevicePeerId
    private val remotePeer = FixtureRemotePeerId
    private val account = FixtureAccountId
    private val now = epochSeconds(10_000)

    private fun harness(env: RouterEnvironment) = RouterHarness(
        FakeIdentities(
            localDeviceId = localPeer,
            devices = mapOf(account to listOf(remotePeer)),
            torEndpoints = mapOf(remotePeer to FixtureTorEndpoint),
        ),
        env,
        tor = RecordingTorTransport(TorEndpoint("self.onion", 80)),
    )

    @Test
    fun sendMessage_persistsOutbox_andAckRemovesRow() = routerTest { env ->
        val h = harness(env)
        h.running {
            h.router.messages.sendMessage(account, sampleTextPayload(), Audience.USERS)
            // Single dispatch path: the row is due immediately and the loop dispatches it.
            val sent = h.tor.awaitSends(1).single().second
            h.outbox.awaitAttempts(1)

            assertTrue(env.stores.outbox.listDueIds(now, nonFileLimit = 100, fileLimit = 100).isEmpty())
            assertEquals(now + RouterConfig().torRetryDelay, env.stores.outbox.earliestPendingRetryAt())

            h.tor.tryEmitIncoming(dispositionOf(sent, from = FixtureTorEndpoint))
            h.outbox.awaitRemoved(sent.packetId)

            assertNull(env.stores.outbox.getByPacketId(sent.packetId))
        }
    }

    @Test
    fun dueOutboxEntry_isRedispatchedOnRouterStart() = routerTest { env ->
        val h = harness(env)
        val envelope = testEnvelope(localPeer, remotePeer)
        env.stores.outbox.enqueue(envelope = envelope, nextRetryAt = now)

        h.running {
            val sent = h.tor.awaitSends(1)
            h.outbox.awaitAttempts(1)

            assertEquals(envelope.packetId, sent.single().second.packetId)
            assertEquals(1L, env.stores.outbox.listAllForTarget(remotePeer).single().attempts)
        }
    }
}

private fun sampleTextPayload(): DagPayload.Text =
    DagPayload.Text(
        messageId = MessageId(Uuid.random()),
        roomId = RoomId(Uuid.random()),
        senderAccountId = AccountId("acct-sender"),
        prevIds = emptyList(),
        createdAt = epochSeconds(0L),
        text = "hello-integration",
        authorDeviceId = PeerId("test-device"),
    )
