package org.yapyap.routing.router

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.yapyap.protection.envelope.MessageProtection
import org.yapyap.protection.service.EnvelopeProtections
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PacketType
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.BinaryEnvelope
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.MessageHeader
import org.yapyap.protocol.envelopes.MessagePayload
import org.yapyap.protocol.envelopes.PacketNackReason
import org.yapyap.protocol.envelopes.PushTarget
import org.yapyap.protocol.envelopes.SystemPayload
import org.yapyap.protocol.identity.AccountIdentity
import org.yapyap.protocol.AccountRole
import org.yapyap.protocol.identity.DeviceIdentity
import org.yapyap.protocol.identity.EncryptionPublicKey
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.identity.SigningPublicKey
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.testfixtures.TestStores
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.transport.tor.RecordingTorTransport
import org.yapyap.transport.tor.TorIncomingEnvelope
import org.yapyap.transport.webrtc.types.WebRtcSessionPhase
import org.yapyap.transport.webrtc.types.WebRtcSessionState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.uuid.Uuid

class DefaultRouterContractTest {

    private val localPeer = PeerId("localrouteraaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
    private val remotePeer = PeerId("remoterouterbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")
    private val remotePeer2 = PeerId("remoteroutercccccccccccccccccccccccccccccccccccccccccccccccccccccc")
    private val selfTor = TorEndpoint("self.onion", 80)
    private val remoteTor = TorEndpoint("remote.onion", 80)

    @Test
    fun start_startsTransports_updatesTorEndpoint_stop_clearsRunning() = routerTest { stores ->
        val identity = identity()
        val h = RouterHarness(identity, stores, tor = RecordingTorTransport(TorEndpoint("self.onion", 4444)))

        h.router.start()

        assertTrue(h.router.isRunning())
        assertEquals(1, h.tor.startCalls)
        assertEquals(listOf(localPeer), h.webRtc.startCalls)
        assertTrue(identity.torUpdates.any { it.first == localPeer })

        h.router.stop()
        assertFalse(h.router.isRunning())
        assertEquals(1, h.tor.stopCalls)
        assertEquals(1, h.webRtc.stopCalls.size)
    }

    @Test
    fun start_throwsWhenAlreadyStarted() = routerTest { stores ->
        val h = RouterHarness(identity(), stores)
        h.running {
            assertFailsWith<IllegalStateException> { h.router.start() }
        }
    }

    @Test
    fun sendMessage_withNoPeers_doesNotSendTor() = routerTest { stores ->
        val empty = AccountId("empty-account")
        val own = AccountId("own-account")
        // An account without devices, and the own account of a single-device user: quiet, never a failure.
        val h = RouterHarness(identity(localAccount = own, devices = mapOf(empty to emptyList(), own to emptyList())), stores)
        h.running {
            for (account in listOf(empty, own)) {
                val result = h.router.messages.sendMessage(account, sampleTextPayload(), Audience.USERS)

                assertEquals(0, result.devicesTotal, account.id)
                assertEquals(0, result.devicesQueued, account.id)
                assertEquals(0, result.devicesDeferred, account.id)
                assertEquals(0, result.devicesFailed, account.id)
                // Every send goes through the outbox, and is stored there before the call returns.
                assertEquals(emptyList(), h.outbox.enqueued.filter { it.packetType == PacketType.MESSAGE }, account.id)
            }
        }
    }

    @Test
    fun sendMessage_usersAudience_skipsRelayDevices() = routerTest { stores ->
        val h = relayOwnerHarness(stores)
        h.running {
            val report = h.router.messages.sendMessage(relayOwner, sampleTextPayload(), Audience.USERS)

            assertEquals(1, report.devicesTotal)
            assertEquals(listOf(remotePeer), h.outbox.messageTargets())
        }
    }

    @Test
    fun sendMessage_everyoneAudience_includesRelayDevices() = routerTest { stores ->
        val h = relayOwnerHarness(stores)
        h.running {
            val report = h.router.messages.sendMessage(relayOwner, sampleTextPayload(), Audience.EVERYONE)

            assertEquals(2, report.devicesTotal)
            assertEquals(setOf(remotePeer, remotePeer2), h.outbox.messageTargets().toSet())
        }
    }

    private val relayOwner = AccountId("relay-owner")

    /** [relayOwner] owns a desktop ([remotePeer]) and a relay ([remotePeer2]), in the real identity store. */
    private suspend fun relayOwnerHarness(stores: TestStores): RouterHarness {
        stores.identity.insertPeerAccount(
            identity = AccountIdentity(relayOwner, "Owner", signingKey = null),
            role = AccountRole.MEMBER,
            status = IdentityStatus.ACTIVE,
            displayName = "Owner",
        )
        val devices = listOf(remotePeer to DeviceType.DESKTOP, remotePeer2 to DeviceType.HEADLESS)
        for ((device, type) in devices) {
            stores.identity.insertPeerDevice(
                accountId = relayOwner,
                deviceType = type,
                identity = DeviceIdentity(device, SigningPublicKey(byteArrayOf(5)), EncryptionPublicKey(byteArrayOf(6))),
                torEndpoint = TorEndpoint("${type.name.lowercase()}.onion", 80),
            )
        }
        return RouterHarness(
            identity(torEndpoints = devices.associate { it.first to TorEndpoint("${it.second.name.lowercase()}.onion", 80) }),
            stores,
            devices = stores.identity,
        )
    }

    @Test
    fun stop_messageNobodyConfirmed_waitsForARelayBeforeTheTransportsStop() = routerTest { stores ->
        val relayTor = TorEndpoint("relay.onion", 80)
        val account = AccountId("silent-account")
        val h = RouterHarness(
            identity(
                devices = mapOf(account to listOf(remotePeer2), AccountId("relay-owner") to listOf(remotePeer)),
                torEndpoints = mapOf(remotePeer to relayTor, remotePeer2 to TorEndpoint("silent.onion", 80)),
            ),
            stores,
        )
        h.running {
            // Hearing from the relay is what makes it usable; this one was never measured.
            h.tor.tryEmitIncoming(inboundMessage(from = relayTor))
            h.tor.awaitSends(1)
            h.router.messages.sendMessage(account, sampleTextPayload(), Audience.USERS)
            h.tor.awaitSends(2)

            val stop = launch { h.router.stop() }
            val copy = h.tor.awaitSends(3).last().second
            assertEquals(PacketType.MESSAGE, copy.packetType)
            assertEquals(remotePeer, copy.target)
            assertEquals(0, h.tor.stopCalls, "still waiting for the relay")

            h.tor.tryEmitIncoming(dispositionOf(copy, from = relayTor))
            stop.join()
            assertEquals(1, h.tor.stopCalls)
        }
    }

    @Test
    fun stop_phoneOwedAWake_waitsForTheProviderBeforeTheTransportsStop() = routerTest { stores ->
        val providerTor = TorEndpoint("provider.onion", 80)
        val phoneTor = TorEndpoint("phone.onion", 80)
        val own = AccountId("own-account")
        val identity = identity(
            localAccount = own,
            devices = mapOf(own to listOf(localPeer, remotePeer2), AccountId("provider-owner") to listOf(remotePeer)),
            torEndpoints = mapOf(remotePeer to providerTor, remotePeer2 to phoneTor),
        )
        identity.pushTargets[remotePeer2] = PushTarget.Fcm("project", "token")
        identity.fcmProviders["project"] = listOf(remotePeer)
        val h = RouterHarness(identity, stores)
        h.tor.unlinkedEndpoints += phoneTor
        h.running {
            h.router.push.wakePhones(listOf(MessageId(Uuid.random())))

            val stop = launch { h.router.stop() }
            val request = h.tor.awaitSends { it.target == remotePeer && isWakeRequest(it) }.first().second
            assertEquals(0, h.tor.stopCalls, "still waiting for the provider")

            h.tor.tryEmitIncoming(dispositionOf(request, from = providerTor))
            stop.join()
            assertEquals(1, h.tor.stopCalls)
        }
    }

    private fun isWakeRequest(envelope: BinaryEnvelope): Boolean =
        envelope.packetType == PacketType.SYSTEM && SystemPayload.decode(envelope.routingHeader) is SystemPayload.PushWake

    @Test
    fun sendMessage_beforeStart_throws() = routerTest { stores ->
        val account = AccountId("not-started-account")
        val h = RouterHarness(identity(devices = mapOf(account to listOf(remotePeer))), stores)

        assertFailsWith<IllegalStateException> {
            h.router.messages.sendMessage(account, sampleTextPayload(), Audience.USERS)
        }
    }

    /** Holds every seal back until two are inside at once, which sealing one device after another never gets to. */
    private class SealsInPairs(private val real: MessageProtection) : MessageProtection by real {
        private val entered = MutableStateFlow(0)

        override suspend fun seal(payload: MessagePayload, finalTarget: PeerId): ByteArray {
            entered.update { it + 1 }
            entered.first { it >= 2 }
            return real.seal(payload, finalTarget)
        }
    }

    @Test
    fun sendMessage_multiplePeers_protectsInParallel() = routerTest { stores ->
        val account = AccountId("multi-device-account")
        val passthrough = passthroughProtections()
        val h = RouterHarness(
            identity(
                devices = mapOf(account to listOf(remotePeer, remotePeer2)),
                torEndpoints = mapOf(
                    remotePeer to TorEndpoint("peer1.onion", 80),
                    remotePeer2 to TorEndpoint("peer2.onion", 80),
                ),
            ),
            stores,
            protections = EnvelopeProtections(
                hop = passthrough.hop,
                signal = passthrough.signal,
                message = SealsInPairs(passthrough.message),
                bootstrap = passthrough.bootstrap,
                file = passthrough.file,
            ),
        )
        h.running {
            val result = h.router.messages.sendMessage(account, sampleTextPayload(), Audience.USERS)

            assertEquals(2, result.devicesTotal)
            assertEquals(2, result.devicesQueued)
            assertEquals(0, result.devicesDeferred)
            assertEquals(0, result.devicesFailed)
            // Dispatch is async via the outbox loop (single dispatch path).
            assertEquals(2, h.tor.awaitSends(2).size)
        }
    }

    @Test
    fun sendMessage_tor_resolvesTorSendWithExpectedEndpoint() = routerTest { stores ->
        val account = AccountId("acc-with-peer")
        val peerTor = TorEndpoint("peer.onion", 443)
        val h = RouterHarness(
            identity(devices = mapOf(account to listOf(remotePeer)), torEndpoints = mapOf(remotePeer to peerTor)),
            stores,
        )
        h.running {
            val result = h.router.messages.sendMessage(account, sampleTextPayload(), Audience.USERS)

            assertEquals(1, result.devicesTotal)
            assertEquals(1, result.devicesQueued)
            assertEquals(0, result.devicesDeferred)
            assertEquals(0, result.devicesFailed)
            val (endpoint, sent) = h.tor.awaitSends(1).single()
            assertEquals(peerTor, endpoint)
            assertEquals(PacketType.MESSAGE, sent.packetType)
        }
    }

    @Test
    fun activity_messageSent_isDeliveringOverAnOpenLink() = routerTest { stores ->
        val account = AccountId("acc-with-peer")
        val h = RouterHarness(
            identity(
                devices = mapOf(account to listOf(remotePeer)),
                torEndpoints = mapOf(remotePeer to TorEndpoint("peer.onion", 443)),
            ),
            stores,
        )
        h.running {
            h.webRtc.simulateEnvelopeChannelOpen(remotePeer)
            h.webRtc.setSessionState(WebRtcSessionState(remotePeer, WebRtcSessionPhase.CONNECTED))

            h.router.messages.sendMessage(account, sampleTextPayload(), Audience.USERS)

            h.router.presence.activity.first { it.linked && it.delivering && it.lastPacketAt != null }
        }
    }

    @Test
    fun inboundMessage_firstReceive_sendsSystemAck() = routerTest { stores ->
        val h = inboundHarness(stores)
        h.running {
            val first = Uuid.random()
            val second = Uuid.random()

            h.tor.tryEmitIncoming(inboundMessage(first))
            h.tor.awaitSends(1)
            // A second packet behind it: anything more the first one caused would be out before its ACK.
            h.tor.tryEmitIncoming(inboundMessage(second))
            val sent = h.tor.awaitSends(2).map { it.second }

            assertEquals(2, sent.size)
            assertSystemAck(sent[0], first)
            assertSystemAck(sent[1], second)
        }
    }

    /**
     * An ACK is a Tor dial back to the sender. Inbound packets are handled one at a
     * time, so an ACK sent inline would hold every packet behind it for as long as that
     * dial takes — observed as 35 received messages stuck behind the first one's ACK.
     */
    @Test
    fun slowAck_doesNotHoldUpTheNextInboundPackets() = routerTest { stores ->
        val h = inboundHarness(stores)
        val ackGate = CompletableDeferred<Unit>()
        h.tor.beforeSend = { target, _ -> if (target == remoteTor) ackGate.await() }
        h.running {
            repeat(3) { h.tor.tryEmitIncoming(inboundMessage()) }
            // All three are processed while the first ACK hangs.
            h.dedup.awaitFirstSeen(3)
            assertEquals(0, h.tor.sendsExcludingHeartbeat().size)

            ackGate.complete(Unit)
            assertEquals(3, h.tor.awaitSends(3).size, "all three ACKs go out once Tor answers")
        }
    }

    @Test
    fun duplicateInboundPacket_invokesDedupTwice_secondSeenAsDuplicate_andReSendsAck() = routerTest { stores ->
        val h = inboundHarness(stores)
        h.running {
            val packetId = Uuid.random()
            val incoming = inboundMessage(packetId)

            h.tor.tryEmitIncoming(incoming)
            h.tor.awaitSends(1)
            h.tor.tryEmitIncoming(incoming)
            val sent = h.tor.awaitSends(2).map { it.second }

            assertEquals(listOf(packetId to true, packetId to false), h.dedup.firstSeenCalls)
            assertEquals(emptyList(), h.dedup.markNackedCalls)
            assertEquals(2, sent.size)
            sent.forEach { assertSystemAck(it, packetId) }
        }
    }

    @Test
    fun expiredInboundPacket_sendsNack_andDuplicateReSendsNack() = routerTest { stores ->
        val h = inboundHarness(stores, clock = FakeClock(epochSeconds(10_001)))
        val packetId = Uuid.random()
        h.assertNackedTwice(
            testEnvelope(remotePeer, localPeer, packetId = packetId, createdAt = epochSeconds(10_000), lifetime = Duration.ZERO),
            PacketNackReason.EXPIRED,
        )
    }

    @Test
    fun wrongTargetInbound_sendsNack_andDuplicateReSendsNack() = routerTest { stores ->
        val other = PeerId("wrongtargetcccccccccccccccccccccccccccccccccccccccccccccccccccccc")
        inboundHarness(stores).assertNackedTwice(inboundMessage(target = other).envelope, PacketNackReason.WRONG_TARGET)
    }

    @Test
    fun decodeFailureInbound_sendsNack_andDuplicateReSendsNack() = routerTest { stores ->
        inboundHarness(stores).assertNackedTwice(
            testEnvelope(remotePeer, localPeer, routingHeader = byteArrayOf(0x00, 0x01, 0x02)),
            PacketNackReason.DECODE_FAILED,
        )
    }

    /** [envelope] arrives twice: refused and recorded once, and answered with the same NACK both times. */
    private suspend fun RouterHarness.assertNackedTwice(envelope: BinaryEnvelope, reason: PacketNackReason) = running {
        val incoming = TorIncomingEnvelope(remoteTor, envelope)

        tor.tryEmitIncoming(incoming)
        tor.awaitSends(1)
        tor.tryEmitIncoming(incoming)
        val sent = tor.awaitSends(2).map { it.second }

        assertEquals(listOf(envelope.packetId to reason), dedup.markNackedCalls)
        assertEquals(2, sent.size)
        sent.forEach { assertSystemNack(it, envelope.packetId, reason) }
    }

    private fun identity(
        localAccount: AccountId = AccountId("local-account"),
        devices: Map<AccountId, List<PeerId>> = emptyMap(),
        torEndpoints: Map<PeerId, TorEndpoint> = emptyMap(),
    ) = FakeIdentities(localPeer, localAccount, devices, torEndpoints = torEndpoints)

    /** remotePeer must be a known device: MESSAGE packets from unknown sources are dropped. */
    private fun inboundHarness(stores: TestStores, clock: Clock = FakeClock(epochSeconds(10_000))) = RouterHarness(
        identity(
            devices = mapOf(AccountId("inbound-test-account") to listOf(remotePeer)),
            torEndpoints = mapOf(remotePeer to remoteTor),
        ),
        stores,
        tor = RecordingTorTransport(selfTor),
        clock = clock,
    )

    private fun inboundMessage(
        packetId: Uuid = Uuid.random(),
        from: TorEndpoint = remoteTor,
        target: PeerId = localPeer,
    ) = TorIncomingEnvelope(
        from,
        testEnvelope(
            source = remotePeer,
            target = target,
            packetId = packetId,
            routingHeader = MessageHeader(origin = remotePeer, finalTarget = target).encode(),
            content = sampleTextPayload().encode(),
        ),
    )

    private fun RecordingPacketOutbox.messageTargets(): List<PeerId> =
        enqueued.filter { it.packetType == PacketType.MESSAGE }.map { it.target }

    private fun assertSystemAck(envelope: BinaryEnvelope, expectedPacketId: Uuid) {
        assertEquals(PacketType.SYSTEM, envelope.packetType)
        val payload = assertIs<SystemPayload.PacketAck>(SystemPayload.decode(envelope.routingHeader))
        assertEquals(expectedPacketId, payload.packetId)
        assertEquals(PacketType.MESSAGE, payload.packetType)
    }

    private fun assertSystemNack(envelope: BinaryEnvelope, expectedPacketId: Uuid, expectedReason: PacketNackReason) {
        assertEquals(PacketType.SYSTEM, envelope.packetType)
        val payload = assertIs<SystemPayload.PacketNack>(SystemPayload.decode(envelope.routingHeader))
        assertEquals(expectedPacketId, payload.packetId)
        assertEquals(expectedReason, payload.reason)
    }
}

private fun sampleTextPayload(): DagPayload.Text =
    DagPayload.Text(
        messageId = MessageId(Uuid.random()),
        roomId = RoomId(Uuid.random()),
        senderAccountId = AccountId("acct-sender"),
        prevIds = emptyList(),
        createdAt = epochSeconds(0L),
        text = "hello-router",
        authorDeviceId = PeerId("test-device"),
    )
