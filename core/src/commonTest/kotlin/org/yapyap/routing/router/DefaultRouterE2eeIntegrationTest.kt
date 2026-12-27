package org.yapyap.routing.router

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.BinaryEnvelope
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.MessageHeader
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.transport.tor.TorIncomingEnvelope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

/**
 * Sprint 1 acceptance: two routers deliver a text message with real Double Ratchet
 * encryption through the full protect → Tor → open path (recording transport, no live mesh).
 */
class DefaultRouterE2eeIntegrationTest {

    @Test
    fun twoRouters_encryptedMessage_deliveredAndDecrypted() = runBlocking {
        // The recipient is up all along, and only starts once the message has already left the sender.
        for (recipientStartsLate in listOf(false, true)) {
            val case = "recipientStartsLate=$recipientStartsLate"
            val routers = twoRouterHarness()
            val (alice, bob) = routers.alice to routers.bob
            val outbound = sampleE2eeTextPayload()
            try {
                withTimeout(30.seconds) {
                    alice.router.start()
                    if (!recipientStartsLate) bob.router.start()
                    // Subscribed before anything arrives: the flow keeps nothing for latecomers.
                    val inbound = async(start = CoroutineStart.UNDISPATCHED) { bob.router.messages.incomingMessages.first() }

                    val result = alice.router.messages.sendMessage(bob.account, outbound, Audience.USERS)
                    assertEquals(1, result.devicesTotal, case)
                    assertEquals(1, result.devicesQueued, case)
                    val sent = alice.tor.awaitSends(1).single().second
                    assertEncryptedWireEnvelope(sent, outbound)

                    if (recipientStartsLate) bob.router.start()
                    bob.tor.tryEmitIncoming(TorIncomingEnvelope(alice.tor.advertisedEndpoint, sent))

                    val text = assertIs<DagPayload.Text>(inbound.await(), case)
                    assertEquals(outbound.messageId, text.messageId, case)
                    assertEquals(outbound.text, text.text, case)
                    assertEquals(outbound.roomId, text.roomId, case)
                }
            } finally {
                routers.close()
            }
        }
    }

    private fun assertEncryptedWireEnvelope(envelope: BinaryEnvelope, outbound: DagPayload.Text) {
        val header = MessageHeader.decode(envelope.routingHeader)
        assertNotNull(header.origin)
        assertNotNull(header.finalTarget)
        assertFalse(
            envelope.content.contentEquals(outbound.encode()),
            "wire content must not be cleartext MessagePayload bytes",
        )
    }
}

private fun sampleE2eeTextPayload(): DagPayload.Text =
    DagPayload.Text(
        messageId = MessageId(Uuid.random()),
        roomId = RoomId(Uuid.random()),
        senderAccountId = AccountId("alice-e2ee-account"),
        prevIds = emptyList(),
        createdAt = epochSeconds(0L),
        text = "hello-e2ee-router",
        authorDeviceId = PeerId("test-device"),
    )
