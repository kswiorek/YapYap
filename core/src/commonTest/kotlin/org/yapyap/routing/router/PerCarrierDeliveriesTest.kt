package org.yapyap.routing.router

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.crypto.store.BootstrapKeySource
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PacketType
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.BinaryEnvelope
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.Intro
import org.yapyap.protocol.identity.AccountIdentity
import org.yapyap.protocol.identity.DeviceIdentity
import org.yapyap.protocol.identity.EncryptionPublicKey
import org.yapyap.protocol.identity.SigningPublicKey
import org.yapyap.routing.router.Audience
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.transport.tor.RecordingTorTransport

class PerCarrierDeliveriesTest {

    private val local = PeerId("percarrierlocalaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
    private val remote = PeerId("percarrierremotebbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")
    private val remoteAccount = AccountId("percarrier-account")
    private val remoteTor = TorEndpoint("remote.onion", 80)
    private val now = 10_000L

    private fun textPayload() = DagPayload.Text(
        messageId = MessageId(Uuid.random()),
        roomId = RoomId(Uuid.random()),
        senderAccountId = AccountId("sender"),
        authorDeviceId = local,
        prevIds = emptyList(),
        createdAt = epochSeconds(now),
        text = "hi",
    )

    private fun introPayload() = Intro(
        version = 1,
        account = AccountIdentity(AccountId("newcomer"), "Newcomer", signingKey = null),
        device = DeviceIdentity(remote, SigningPublicKey(byteArrayOf(3)), EncryptionPublicKey(byteArrayOf(4))),
        deviceType = DeviceType.DESKTOP,
        torEndpoint = TorEndpoint("newcomer.onion", 80),
        dagHeadTipIds = emptyList(),
    )

    private fun ackOf(sent: BinaryEnvelope) = dispositionOf(sent, from = remoteTor)

    @Test
    fun messageAck_onlyOnMessages_bootstrapAck_onlyOnBootstrap() = routerTest { stores ->
        val crypto = DefaultCryptoProvider()
        val bootstrapSecret = ByteArray(32) { 7 }
        val h = RouterHarness(
            FakeIdentities(
                local,
                devices = mapOf(remoteAccount to listOf(remote)),
                torEndpoints = mapOf(remote to remoteTor),
            ),
            stores,
            tor = RecordingTorTransport(TorEndpoint("self.onion", 80)),
            clock = FakeClock(epochSeconds(now)),
            config = RouterConfig(retryLoopMaxIdlePoll = 1.seconds),
            protections = passthroughProtections(crypto = crypto, keySource = BootstrapKeySource { bootstrapSecret }),
        )
        h.running {
            coroutineScope {
                val messageDeliveries = MutableStateFlow<List<MessageAck>>(emptyList())
                val bootstrapDeliveries = MutableStateFlow<List<BootstrapAck>>(emptyList())
                val mj = launch(start = CoroutineStart.UNDISPATCHED) {
                    h.router.messages.deliveries.collect { ack -> messageDeliveries.update { it + ack } }
                }
                val bj = launch(start = CoroutineStart.UNDISPATCHED) {
                    h.router.bootstrap.deliveries.collect { ack -> bootstrapDeliveries.update { it + ack } }
                }

                // MESSAGE path.
                h.router.messages.sendMessage(remoteAccount, textPayload(), Audience.USERS)
                h.tor.tryEmitIncoming(ackOf(h.outbox.awaitEnqueued { it.packetType == PacketType.MESSAGE }))
                messageDeliveries.first { it.isNotEmpty() }

                // BOOTSTRAP path. Its delivery comes after everything the message's ACK caused.
                h.router.bootstrap.sendBootstrap(introPayload(), target = remote, sharedSecret = bootstrapSecret)
                h.tor.tryEmitIncoming(ackOf(h.outbox.awaitEnqueued { it.packetType == PacketType.BOOTSTRAP }))
                bootstrapDeliveries.first { it.isNotEmpty() }

                assertEquals(1, bootstrapDeliveries.value.size, "MESSAGE ACK must not appear on bootstrap.deliveries")
                assertEquals(1, messageDeliveries.value.size, "BOOTSTRAP ACK must not appear on messages.deliveries")
                mj.cancel()
                bj.cancel()
            }
        }
    }
}
