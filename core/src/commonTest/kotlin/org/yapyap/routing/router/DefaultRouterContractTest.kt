package org.yapyap.routing.router


import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PacketType
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.PushTarget
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.BinaryEnvelope
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.MessageHeader
import org.yapyap.protocol.envelopes.PacketNackReason
import org.yapyap.protocol.envelopes.SystemPayload
import org.yapyap.protocol.identity.DeviceIdentity
import org.yapyap.protocol.identity.EncryptionPublicKey
import org.yapyap.protocol.identity.SigningPublicKey
import org.yapyap.routing.store.PacketDeduplicator
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.transport.tor.RecordingTorTransport
import org.yapyap.transport.tor.TorIncomingEnvelope
import org.yapyap.transport.webrtc.RecordingWebRtcTransport
import org.yapyap.transport.webrtc.types.WebRtcSessionPhase
import org.yapyap.transport.webrtc.types.WebRtcSessionState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

class DefaultRouterContractTest {

    private val localPeer =
        PeerId("localrouteraaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
    private val remotePeer =
        PeerId("remoterouterbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")
    private val remotePeer2 =
        PeerId("remoteroutercccccccccccccccccccccccccccccccccccccccccccccccccccccc")

    private fun localDevice(): DeviceIdentity =
        DeviceIdentity(
            deviceId = localPeer,
            signingKey = SigningPublicKey(byteArrayOf(1)),
            encryptionKey = EncryptionPublicKey(byteArrayOf(2)),
        )

    @Test
    fun start_startsTransports_updatesTorEndpoint_stop_clearsRunning() = runBlocking {
        val tor = RecordingTorTransport(TorEndpoint("self.onion", 4444))
        val web = RecordingWebRtcTransport()
        val identity = FakeIdentityResolverForRouter(localDevice = localDevice())
        val router = defaultRouterUnderTest(tor = tor, webRtc = web, identity = identity)

        router.start()

        assertTrue(router.isRunning())
        assertEquals(1, tor.startCalls)
        assertEquals(1, web.startCalls.size)
        assertEquals(localPeer, web.startCalls.single())
        assertTrue(identity.torUpdates.any { it.first == localPeer })

        router.stop()
        assertTrue(!router.isRunning())
        assertEquals(1, tor.stopCalls)
        assertEquals(1, web.stopCalls.size)
    }

    @Test
    fun start_throwsWhenAlreadyStarted() = runBlocking {
        val router =
            defaultRouterUnderTest(
                identity = FakeIdentityResolverForRouter(localDevice = localDevice()),
            )
        router.start()
        assertFailsWith<IllegalStateException> {
            router.start()
        }
        router.stop()
    }

    @Test
    fun sendMessage_withNoPeers_doesNotSendTor() = runBlocking {
        val tor = RecordingTorTransport()
        val targetAccount = AccountId("empty-account")
        val identity =
            FakeIdentityResolverForRouter(
                localDevice = localDevice(),
                peersByAccount = mapOf(targetAccount to emptyList()),
            )
        val router = defaultRouterUnderTest(tor = tor, identity = identity)
        router.start()

        val payload = sampleTextPayload()
        val result = router.messages.sendMessage(targetAccount, payload, Audience.USERS)

        assertEquals(0, result.devicesTotal)
        assertEquals(0, result.devicesQueued)
        assertEquals(0, result.devicesDeferred)
        assertEquals(0, result.devicesFailed)
        assertTrue(tor.sends.isEmpty())
        router.stop()
    }

    @Test
    fun sendMessage_toOwnAccountWithNoOtherDevices_returnsEmptyReport() = runBlocking {
        val tor = RecordingTorTransport()
        val ownAccount = AccountId("own-account")
        val identity =
            FakeIdentityResolverForRouter(
                localDevice = localDevice(),
                peersByAccount = mapOf(ownAccount to emptyList()),
                localAccount = ownAccount,
            )
        val router = defaultRouterUnderTest(tor = tor, identity = identity)
        router.start()

        val result = router.messages.sendMessage(ownAccount, sampleTextPayload(), Audience.USERS)

        // Quiet steady state for single-device users — covered by the pull path, never a failure.
        assertEquals(0, result.devicesTotal)
        assertEquals(0, result.devicesQueued)
        assertEquals(0, result.devicesDeferred)
        assertEquals(0, result.devicesFailed)
        assertTrue(tor.sends.isEmpty())
        router.stop()
    }

    @Test
    fun sendMessage_usersAudience_skipsRelayDevices() = runBlocking {
        val target = AccountId("relay-owner")
        val user = PeerId("ownerphone0000000000000000000000000000000000000000000000000000")
        val relay = PeerId("ownerrelay0000000000000000000000000000000000000000000000000000")
        val identity = FakeIdentityResolverForRouter(
            localDevice = localDevice(),
            peersByAccount = mapOf(target to listOf(user, relay)),
            torByPeer = mutableMapOf(user to TorEndpoint("user.onion", 80), relay to TorEndpoint("relay.onion", 80)),
            relayDevices = setOf(relay),
        )
        val outbox = TrackingPacketOutbox()
        val router = defaultRouterUnderTest(identity = identity, outbox = outbox)
        router.start()

        val report = router.messages.sendMessage(target, sampleTextPayload(), Audience.USERS)

        assertEquals(1, report.devicesTotal)
        assertEquals(listOf(user), outbox.enqueued.filter { it.packetType == PacketType.MESSAGE }.map { it.target })
        router.stop()
    }

    @Test
    fun sendMessage_everyoneAudience_includesRelayDevices() = runBlocking {
        val target = AccountId("relay-owner")
        val user = PeerId("ownerphone0000000000000000000000000000000000000000000000000000")
        val relay = PeerId("ownerrelay0000000000000000000000000000000000000000000000000000")
        val identity = FakeIdentityResolverForRouter(
            localDevice = localDevice(),
            peersByAccount = mapOf(target to listOf(user, relay)),
            torByPeer = mutableMapOf(user to TorEndpoint("user.onion", 80), relay to TorEndpoint("relay.onion", 80)),
            relayDevices = setOf(relay),
        )
        val router = defaultRouterUnderTest(identity = identity)
        router.start()

        val report = router.messages.sendMessage(target, sampleTextPayload(), Audience.EVERYONE)

        assertEquals(2, report.devicesTotal)
        router.stop()
    }

    @Test
    fun stop_messageNobodyConfirmed_waitsForARelayBeforeTheTransportsStop() = runBlocking {
        val tor = RecordingTorTransport()
        val relayTor = TorEndpoint("relay.onion", 80)
        val account = AccountId("silent-account")
        val identity = FakeIdentityResolverForRouter(
            localDevice = localDevice(),
            peersByAccount = mapOf(account to listOf(remotePeer2), AccountId("relay-owner") to listOf(remotePeer)),
            torByPeer = mutableMapOf(remotePeer to relayTor, remotePeer2 to TorEndpoint("silent.onion", 80)),
        )
        val router = defaultRouterUnderTest(tor = tor, identity = identity)
        router.start()
        // Hearing from the relay is what makes it usable; this one was never measured.
        tor.tryEmitIncoming(inboundTorMessage(Uuid.random(), relayTor))
        withTimeout(10.seconds) { tor.awaitMessageSendCount(1) }
        router.messages.sendMessage(account, sampleTextPayload(), Audience.USERS)
        withTimeout(10.seconds) { tor.awaitMessageSendCount(2) }

        val stop = launch(Dispatchers.Default) { router.stop() }
        withTimeout(5.seconds) { tor.awaitMessageSendCount(3) }
        val copy = tor.sendsExcludingHeartbeat().last().second
        assertEquals(PacketType.MESSAGE, copy.packetType)
        assertEquals(remotePeer, copy.target)
        assertEquals(0, tor.stopCalls, "still waiting for the relay")

        tor.tryEmitIncoming(ackOf(copy, relayTor))
        withTimeout(5.seconds) { stop.join() }
        assertEquals(1, tor.stopCalls)
    }

    @Test
    fun stop_phoneOwedAWake_waitsForTheProviderBeforeTheTransportsStop() = runBlocking {
        val tor = RecordingTorTransport()
        val providerTor = TorEndpoint("provider.onion", 80)
        val phoneTor = TorEndpoint("phone.onion", 80)
        tor.unlinkedEndpoints += phoneTor
        val ownAccount = AccountId("own-account")
        val identity = FakeIdentityResolverForRouter(
            localDevice = localDevice(),
            peersByAccount = mapOf(ownAccount to listOf(localPeer, remotePeer2), AccountId("provider-owner") to listOf(remotePeer)),
            torByPeer = mutableMapOf(remotePeer to providerTor, remotePeer2 to phoneTor),
            localAccount = ownAccount,
        )
        identity.pushTargets[remotePeer2] = PushTarget.Fcm("project", "token")
        identity.fcmProviders["project"] = listOf(remotePeer)
        val router = defaultRouterUnderTest(tor = tor, identity = identity)
        router.start()
        router.push.wakePhones(listOf(MessageId(Uuid.random())))

        val stop = launch(Dispatchers.Default) { router.stop() }
        val request = withTimeout(5.seconds) {
            var asked: BinaryEnvelope? = null
            while (asked == null) {
                delay(10.milliseconds)
                asked = tor.sends.map { it.second }.firstOrNull { it.target == remotePeer && isWakeRequest(it) }
            }
            asked
        }
        assertEquals(0, tor.stopCalls, "still waiting for the provider")

        tor.tryEmitIncoming(ackOf(request, providerTor))
        withTimeout(5.seconds) { stop.join() }
        assertEquals(1, tor.stopCalls)
    }

    private fun isWakeRequest(envelope: BinaryEnvelope): Boolean =
        envelope.packetType == PacketType.SYSTEM && SystemPayload.decode(envelope.routingHeader) is SystemPayload.PushWake

    /** [sent]'s target, at [endpoint], confirms it. */
    private fun ackOf(sent: BinaryEnvelope, endpoint: TorEndpoint) = TorIncomingEnvelope(
        endpoint,
        BinaryEnvelope(
            packetId = Uuid.random(),
            packetType = PacketType.SYSTEM,
            dispositionRequested = false,
            createdAt = epochSeconds(10_000L),
            expiresAt = epochSeconds(11_000L),
            source = sent.target,
            target = localPeer,
            routingHeader = SystemPayload.PacketAck(packetId = sent.packetId, packetType = sent.packetType).encode(),
            content = ByteArray(0),
            signature = ByteArray(BinaryEnvelope.SIGNATURE_BYTES),
        ),
    )

    @Test
    fun sendMessage_beforeStart_throws() = runBlocking {
        val account = AccountId("not-started-account")
        val identity =
            FakeIdentityResolverForRouter(
                localDevice = localDevice(),
                peersByAccount = mapOf(account to listOf(remotePeer)),
            )
        val router = defaultRouterUnderTest(identity = identity)

        assertFailsWith<IllegalStateException> {
            router.messages.sendMessage(account, sampleTextPayload(), Audience.USERS)
        }
        Unit
    }

    @Test
    fun sendMessage_multiplePeers_protectsInParallel() = runBlocking {
        val tor = RecordingTorTransport()
        val account = AccountId("multi-device-account")
        val tracking =
            ConcurrencyTrackingEnvelopeProtectionService(
                delegate = PassthroughFakeEnvelopeProtectionService(),
                protectDelayMillis = 200,
            )
        val identity =
            FakeIdentityResolverForRouter(
                localDevice = localDevice(),
                peersByAccount = mapOf(account to listOf(remotePeer, remotePeer2)),
                torByPeer = mutableMapOf(
                    remotePeer to TorEndpoint("peer1.onion", 80),
                    remotePeer2 to TorEndpoint("peer2.onion", 80),
                ),
            )
        val router =
            defaultRouterUnderTest(
                tor = tor,
                identity = identity,
                envelopeProtections = tracking.protections,
            )

        router.start()
        val result = router.messages.sendMessage(account, sampleTextPayload(), Audience.USERS)

        assertEquals(2, result.devicesTotal)
        assertEquals(2, result.devicesQueued)
        assertEquals(0, result.devicesDeferred)
        assertEquals(0, result.devicesFailed)
        // Dispatch is async via the outbox loop (single dispatch path).
        withTimeout(10.seconds) { tor.awaitMessageSendCount(2) }
        assertEquals(2, tor.sendsExcludingHeartbeat().size)
        assertTrue(
            tracking.maxConcurrentProtects >= 2,
            "expected concurrent protectMessage calls but max was ${tracking.maxConcurrentProtects}",
        )
        router.stop()
    }

    @Test
    fun sendMessage_tor_resolvesTorSendWithExpectedEndpoint() = runBlocking {
        val tor = RecordingTorTransport()
        val account = AccountId("acc-with-peer")
        val peerTor = TorEndpoint("peer.onion", 443)
        val torMap = mutableMapOf(remotePeer to peerTor)
        val identity =
            FakeIdentityResolverForRouter(
                localDevice = localDevice(),
                peersByAccount = mapOf(account to listOf(remotePeer)),
                torByPeer = torMap,
            )
        val router = defaultRouterUnderTest(tor = tor, identity = identity)
        router.start()

        val result = router.messages.sendMessage(account, sampleTextPayload(), Audience.USERS)

        assertEquals(1, result.devicesTotal)
        assertEquals(1, result.devicesQueued)
        assertEquals(0, result.devicesDeferred)
        assertEquals(0, result.devicesFailed)
        // Dispatch is async via the outbox loop (single dispatch path).
        withTimeout(10.seconds) { tor.awaitMessageSendCount(1) }
        assertEquals(1, tor.sendsExcludingHeartbeat().size)
        assertEquals(peerTor, tor.sendsExcludingHeartbeat()[0].first)
        assertEquals(PacketType.MESSAGE, tor.sendsExcludingHeartbeat()[0].second.packetType)
        router.stop()
    }

    @Test
    fun activity_messageSent_isDeliveringOverAnOpenLink() = runBlocking {
        val account = AccountId("acc-with-peer")
        val webRtc = RecordingWebRtcTransport()
        val identity = FakeIdentityResolverForRouter(
            localDevice = localDevice(),
            peersByAccount = mapOf(account to listOf(remotePeer)),
            torByPeer = mutableMapOf(remotePeer to TorEndpoint("peer.onion", 443)),
        )
        val router = defaultRouterUnderTest(webRtc = webRtc, identity = identity)
        router.start()
        webRtc.simulateEnvelopeChannelOpen(remotePeer)
        webRtc.setSessionState(WebRtcSessionState(remotePeer, WebRtcSessionPhase.CONNECTED))

        router.messages.sendMessage(account, sampleTextPayload(), Audience.USERS)

        withTimeout(10.seconds) {
            router.presence.activity.first { it.linked && it.delivering && it.lastPacketAt != null }
        }
        router.stop()
    }

    @Test
    fun inboundMessage_firstReceive_sendsSystemAck() = runBlocking {
        val tor = RecordingTorTransport(TorEndpoint("self.onion", 80))
        val remoteTor = TorEndpoint("remote.onion", 80)
        val router = routerForInboundTests(tor, remoteTor)

        router.start()

        val packetId = Uuid.random()
        val incoming = inboundTorMessage(packetId = packetId, remoteTor = remoteTor)

        tor.tryEmitIncoming(incoming)
        delay(400.milliseconds)

        assertEquals(1, tor.sendsExcludingHeartbeat().size)
        assertSystemAck(
            envelope = tor.sendsExcludingHeartbeat().single().second,
            expectedPacketId = packetId,
            expectedPacketType = PacketType.MESSAGE,
        )

        router.stop()
    }

    /**
     * An ACK is a Tor dial back to the sender. Inbound packets are handled one at a
     * time, so an ACK sent inline would hold every packet behind it for as long as that
     * dial takes — observed as 35 received messages stuck behind the first one's ACK.
     */
    @Test
    fun slowAck_doesNotHoldUpTheNextInboundPackets() = runBlocking {
        val tor = RecordingTorTransport(TorEndpoint("self.onion", 80))
        val remoteTor = TorEndpoint("remote.onion", 80)
        val ackGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        tor.beforeSend = { target, _ -> if (target == remoteTor) ackGate.await() }
        val recordingDedup = RecordingPacketDeduplicator(InMemoryPacketDeduplicator())
        val router = routerForInboundTests(tor = tor, remoteTor = remoteTor, dedup = recordingDedup)
        router.start()

        repeat(3) { tor.tryEmitIncoming(inboundTorMessage(packetId = Uuid.random(), remoteTor = remoteTor)) }
        delay(400.milliseconds)
        assertEquals(3, recordingDedup.firstSeenCalls.size, "all three were processed while the first ACK hangs")
        assertEquals(0, tor.sendsExcludingHeartbeat().size)

        ackGate.complete(Unit)
        delay(400.milliseconds)
        assertEquals(3, tor.sendsExcludingHeartbeat().size, "all three ACKs go out once Tor answers")
        router.stop()
    }

    @Test
    fun duplicateInboundPacket_invokesDedupTwice_secondSeenAsDuplicate_andReSendsAck() = runBlocking {
        val tor = RecordingTorTransport(TorEndpoint("self.onion", 80))
        val remoteTor = TorEndpoint("remote.onion", 80)
        val innerDedup = InMemoryPacketDeduplicator()
        val recordingDedup = RecordingPacketDeduplicator(innerDedup)
        val router =
            routerForInboundTests(
                tor = tor,
                remoteTor = remoteTor,
                dedup = recordingDedup,
            )

        router.start()

        val packetId = Uuid.random()
        val incoming = inboundTorMessage(packetId = packetId, remoteTor = remoteTor)

        tor.tryEmitIncoming(incoming)
        delay(400.milliseconds)
        tor.tryEmitIncoming(incoming)
        delay(400.milliseconds)

        assertEquals(2, recordingDedup.firstSeenCalls.size)
        assertEquals(packetId, recordingDedup.firstSeenCalls[0].first)
        assertEquals(packetId, recordingDedup.firstSeenCalls[1].first)
        assertTrue(recordingDedup.firstSeenResults[0])
        assertTrue(!recordingDedup.firstSeenResults[1])
        assertTrue(recordingDedup.markNackedCalls.isEmpty())

        assertEquals(2, tor.sendsExcludingHeartbeat().size)
        assertSystemAck(tor.sendsExcludingHeartbeat()[0].second, packetId, PacketType.MESSAGE)
        assertSystemAck(tor.sendsExcludingHeartbeat()[1].second, packetId, PacketType.MESSAGE)

        router.stop()
    }

    @Test
    fun expiredInboundPacket_sendsNack_andDuplicateReSendsNack() = runBlocking {
        val tor = RecordingTorTransport(TorEndpoint("self.onion", 80))
        val remoteTor = TorEndpoint("remote.onion", 80)
        val recordingDedup = RecordingPacketDeduplicator(InMemoryPacketDeduplicator())
        val router =
            routerForInboundTests(
                tor = tor,
                remoteTor = remoteTor,
                dedup = recordingDedup,
                clock = FakeClock(epochSeconds(10_001L)),
            )

        router.start()

        val packetId = Uuid.random()
        val incoming =
            inboundTorMessage(
                packetId = packetId,
                remoteTor = remoteTor,
                expiresAt = 10_000L,
            )

        tor.tryEmitIncoming(incoming)
        delay(400.milliseconds)
        tor.tryEmitIncoming(incoming)
        delay(400.milliseconds)

        assertEquals(1, recordingDedup.markNackedCalls.size)
        assertEquals(PacketNackReason.EXPIRED, recordingDedup.markNackedCalls.single().third)

        assertEquals(2, tor.sendsExcludingHeartbeat().size)
        assertSystemNack(tor.sendsExcludingHeartbeat()[0].second, packetId, PacketNackReason.EXPIRED)
        assertSystemNack(tor.sendsExcludingHeartbeat()[1].second, packetId, PacketNackReason.EXPIRED)

        router.stop()
    }

    @Test
    fun wrongTargetInbound_sendsNack_andDuplicateReSendsNack() = runBlocking {
        val tor = RecordingTorTransport(TorEndpoint("self.onion", 80))
        val remoteTor = TorEndpoint("remote.onion", 80)
        val recordingDedup = RecordingPacketDeduplicator(InMemoryPacketDeduplicator())
        val router =
            routerForInboundTests(
                tor = tor,
                remoteTor = remoteTor,
                dedup = recordingDedup,
            )

        router.start()

        val packetId = Uuid.random()
        val incoming =
            inboundTorMessage(
                packetId = packetId,
                remoteTor = remoteTor,
                target = PeerId("wrongtargetcccccccccccccccccccccccccccccccccccccccccccccccccccccc"),
            )

        tor.tryEmitIncoming(incoming)
        delay(400.milliseconds)
        tor.tryEmitIncoming(incoming)
        delay(400.milliseconds)

        assertEquals(1, recordingDedup.markNackedCalls.size)
        assertEquals(PacketNackReason.WRONG_TARGET, recordingDedup.markNackedCalls.single().third)

        assertEquals(2, tor.sendsExcludingHeartbeat().size)
        assertSystemNack(tor.sendsExcludingHeartbeat()[0].second, packetId, PacketNackReason.WRONG_TARGET)
        assertSystemNack(tor.sendsExcludingHeartbeat()[1].second, packetId, PacketNackReason.WRONG_TARGET)

        router.stop()
    }

    @Test
    fun decodeFailureInbound_sendsNack_andDuplicateReSendsNack() = runBlocking {
        val tor = RecordingTorTransport(TorEndpoint("self.onion", 80))
        val remoteTor = TorEndpoint("remote.onion", 80)
        val recordingDedup = RecordingPacketDeduplicator(InMemoryPacketDeduplicator())
        val router =
            routerForInboundTests(
                tor = tor,
                remoteTor = remoteTor,
                dedup = recordingDedup,
            )

        router.start()

        val packetId = Uuid.random()
        val incoming =
            TorIncomingEnvelope(
                remoteTor,
                BinaryEnvelope(
                    packetId = packetId,
                    packetType = PacketType.MESSAGE,
                    dispositionRequested = true,
                    createdAt = epochSeconds(10_000L),
                    expiresAt = epochSeconds(11_000L),
                    source = remotePeer,
                    target = localPeer,
                    routingHeader = byteArrayOf(0x00, 0x01, 0x02),
                    content = byteArrayOf(),
                    signature = ByteArray(BinaryEnvelope.SIGNATURE_BYTES),
                ),
            )

        tor.tryEmitIncoming(incoming)
        delay(400.milliseconds)
        tor.tryEmitIncoming(incoming)
        delay(400.milliseconds)

        assertEquals(1, recordingDedup.markNackedCalls.size)
        assertEquals(PacketNackReason.DECODE_FAILED, recordingDedup.markNackedCalls.single().third)

        assertEquals(2, tor.sendsExcludingHeartbeat().size)
        assertSystemNack(tor.sendsExcludingHeartbeat()[0].second, packetId, PacketNackReason.DECODE_FAILED)
        assertSystemNack(tor.sendsExcludingHeartbeat()[1].second, packetId, PacketNackReason.DECODE_FAILED)

        router.stop()
    }

    private fun routerForInboundTests(
        tor: RecordingTorTransport,
        remoteTor: TorEndpoint,
        dedup: PacketDeduplicator = InMemoryPacketDeduplicator(),
        clock: Clock = FakeClock(epochSeconds(10_000L)),
    ): DefaultRouter {
        val torMap = mutableMapOf(remotePeer to remoteTor)
        val identity =
            FakeIdentityResolverForRouter(
                localDevice = localDevice(),
                // remotePeer must be a known device: MESSAGE packets from unknown
                // sources are dropped by the inbound unknown-device policy.
                peersByAccount = mapOf(AccountId("inbound-test-account") to listOf(remotePeer)),
                torByPeer = torMap,
            )
        return defaultRouterUnderTest(
            tor = tor,
            identity = identity,
            dedup = dedup,
            clock = clock,
        )
    }

    private fun inboundTorMessage(
        packetId: Uuid,
        remoteTor: TorEndpoint,
        text: DagPayload.Text = sampleTextPayload(),
        expiresAt: Long = 11_000L,
        target: PeerId = localPeer,
    ): TorIncomingEnvelope {
        val bin =
            BinaryEnvelope(
                packetId = packetId,
                packetType = PacketType.MESSAGE,
                dispositionRequested = true,
                createdAt = epochSeconds(10_000L),
                expiresAt = epochSeconds(expiresAt),
                source = remotePeer,
                target = target,
                routingHeader = MessageHeader(origin = remotePeer, finalTarget = target).encode(),
                content = text.encode(),
                signature = ByteArray(BinaryEnvelope.SIGNATURE_BYTES),
            )
        return TorIncomingEnvelope(remoteTor, bin)
    }

    private fun assertSystemAck(
        envelope: BinaryEnvelope,
        expectedPacketId: Uuid,
        expectedPacketType: PacketType,
    ) {
        assertEquals(PacketType.SYSTEM, envelope.packetType)
        val payload = SystemPayload.decode(envelope.routingHeader)
        assertTrue(payload is SystemPayload.PacketAck, "expected PacketAck but was ${payload::class.simpleName}")
        assertEquals(expectedPacketId, payload.packetId)
        assertEquals(expectedPacketType, payload.packetType)
    }

    private fun assertSystemNack(
        envelope: BinaryEnvelope,
        expectedPacketId: Uuid,
        expectedReason: PacketNackReason,
    ) {
        assertEquals(PacketType.SYSTEM, envelope.packetType)
        val payload = SystemPayload.decode(envelope.routingHeader)
        assertTrue(payload is SystemPayload.PacketNack, "expected PacketNack but was ${payload::class.simpleName}")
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
