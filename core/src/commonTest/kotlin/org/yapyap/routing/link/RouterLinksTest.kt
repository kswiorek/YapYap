package org.yapyap.routing.link


import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import org.yapyap.protection.sampleTextPayload
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.PacketType
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.BinaryEnvelope
import org.yapyap.protocol.envelopes.SystemPayload
import org.yapyap.protocol.identity.DeviceIdentity
import org.yapyap.protocol.identity.EncryptionPublicKey
import org.yapyap.protocol.identity.SigningPublicKey
import org.yapyap.routing.router.Audience
import org.yapyap.routing.router.FakeIdentityResolverForRouter
import org.yapyap.routing.router.RouterConfig
import org.yapyap.routing.router.TrackingPacketOutbox
import org.yapyap.routing.router.defaultRouterUnderTest
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.transport.session.SessionPhase
import org.yapyap.transport.tor.RecordingTorTransport
import org.yapyap.transport.tor.TorIncomingEnvelope
import org.yapyap.transport.tor.TorLinkId
import org.yapyap.transport.tor.TorSessionState
import org.yapyap.transport.webrtc.RecordingWebRtcTransport
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

/** How the router uses links: adopting inbound Tor streams, replying on them, waiting for them. */
class RouterLinksTest {

    private val localPeer = PeerId("linkslocalaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
    private val remotePeer = PeerId("linksremotebbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")
    private val remoteTor = TorEndpoint("remote.onion", 80)
    private val account = AccountId("links-account")
    private val now = 10_000L

    private fun router(tor: RecordingTorTransport, outbox: TrackingPacketOutbox = TrackingPacketOutbox()) =
        defaultRouterUnderTest(
            tor = tor,
            identity = FakeIdentityResolverForRouter(
                localDevice = DeviceIdentity(
                    deviceId = localPeer,
                    signingKey = SigningPublicKey(byteArrayOf(1)),
                    encryptionKey = EncryptionPublicKey(byteArrayOf(2)),
                ),
                peersByAccount = mapOf(account to listOf(remotePeer)),
                torByPeer = mutableMapOf(remotePeer to remoteTor),
            ),
            outbox = outbox,
            clock = FakeClock(epochSeconds(now)),
            routerConfig = RouterConfig(retryLoopMaxIdlePoll = 1.seconds),
        )

    private fun inboundSystem(
        payload: SystemPayload,
        link: TorLinkId?,
        expiresAt: Long = now + 1_000,
        dispositionRequested: Boolean = false,
        source: PeerId = remotePeer,
        from: TorEndpoint = remoteTor,
    ): TorIncomingEnvelope {
        val envelope = BinaryEnvelope(
            packetId = Uuid.random(),
            packetType = PacketType.SYSTEM,
            dispositionRequested = dispositionRequested,
            createdAt = epochSeconds(minOf(now, expiresAt - 60)),
            expiresAt = epochSeconds(expiresAt),
            source = source,
            target = localPeer,
            routingHeader = payload.encode(),
            content = ByteArray(0),
            signature = ByteArray(BinaryEnvelope.SIGNATURE_BYTES),
        )
        return TorIncomingEnvelope(from, envelope, link)
    }

    private fun ping() = SystemPayload.Ping(
        pingId = Uuid.random(),
        isReply = false,
        selfReportedAvailability = 0.5,
        roomFrontiers = emptyList(),
    )

    @Test
    fun authenticatedPingOnAStream_adoptsItAsThePeersLink() = runBlocking {
        val tor = RecordingTorTransport(TorEndpoint("self.onion", 80))
        val router = router(tor)
        router.start()
        try {
            tor.tryEmitIncoming(inboundSystem(ping(), link = TorLinkId(7)))
            withTimeout(5.seconds) { while (tor.adoptCalls.isEmpty()) yield() }
            assertEquals(listOf(TorLinkId(7) to remoteTor), tor.adoptCalls)
        } finally {
            router.stop()
        }
    }

    /** How often lookups are refreshed once an open to [remotePeer] failed for [reason]. */
    private fun refreshesAfterFailedOpen(reason: String, online: Boolean): Int = runBlocking {
        val tor = RecordingTorTransport(TorEndpoint("self.onion", 80))
        tor.unlinkedEndpoints += remoteTor
        val router = router(tor)
        router.start()
        try {
            if (online) {
                tor.tryEmitIncoming(inboundSystem(ping(), link = TorLinkId(7)))
                withTimeout(5.seconds) { while (tor.adoptCalls.isEmpty()) yield() }
            }
            withTimeout(5.seconds) { while (tor.openSessionCalls.isEmpty()) yield() }
            // An open counts as failed only once it was seen under way.
            tor.setSessionState(remoteTor, SessionPhase.NEGOTIATING)
            delay(100.milliseconds)
            tor.setSessionState(remoteTor, SessionPhase.FAILED, reason)
            withTimeoutOrNull(500.milliseconds) { while (tor.refreshOnionLookupsCalls == 0) yield() }
            tor.refreshOnionLookupsCalls
        } finally {
            router.stop()
        }
    }

    @Test
    fun failedOpen_toAnOnlinePeer_refreshesTheLookup() {
        assertEquals(1, refreshesAfterFailedOpen(TorSessionState.REASON_ONION_NOT_FOUND, online = true))
        assertEquals(1, refreshesAfterFailedOpen(TorSessionState.REASON_DIAL_TIMED_OUT, online = true))
    }

    @Test
    fun failedOpen_toAPeerNotKnownOnline_orForAnotherReason_keepsTheLookup() {
        assertEquals(0, refreshesAfterFailedOpen(TorSessionState.REASON_DIAL_TIMED_OUT, online = false))
        assertEquals(0, refreshesAfterFailedOpen("relay overloaded", online = true))
    }

    @Test
    fun otherAuthenticatedTraffic_doesNotAdoptTheStream() = runBlocking {
        val tor = RecordingTorTransport(TorEndpoint("self.onion", 80))
        val router = router(tor)
        router.start()
        try {
            tor.tryEmitIncoming(
                inboundSystem(
                    SystemPayload.PacketAck(Uuid.random(), PacketType.MESSAGE),
                    link = TorLinkId(7)
                )
            )
            delay(300.milliseconds)
            assertTrue(tor.adoptCalls.isEmpty(), "only a ping proves who dialed the stream")
        } finally {
            router.stop()
        }
    }

    @Test
    fun dispositions_goBackOnTheStreamThePacketArrivedOn() = runBlocking {
        val tor = RecordingTorTransport(TorEndpoint("self.onion", 80))
        val router = router(tor)
        router.start()
        try {
            // Expired on arrival: answered with a NACK, which must ride the arrival stream.
            tor.tryEmitIncoming(
                inboundSystem(ping(), link = TorLinkId(9), expiresAt = now - 1, dispositionRequested = true),
            )
            withTimeout(5.seconds) { tor.awaitMessageSendCount(1) }
            val nackIndex = tor.sends.indexOfFirst { (_, envelope) ->
                envelope.packetType == PacketType.SYSTEM &&
                        SystemPayload.decode(envelope.routingHeader) is SystemPayload.PacketNack
            }
            assertEquals(TorLinkId(9), tor.sendVias[nackIndex])
        } finally {
            router.stop()
        }
    }

    @Test
    fun messageToAnUnlinkedPeer_waitsForTheLink_thenGoesAtOnce() = runBlocking {
        val tor = RecordingTorTransport(TorEndpoint("self.onion", 80))
        tor.unlinkedEndpoints += remoteTor
        val router = router(tor)
        router.start()
        try {
            router.messages.sendMessage(account, sampleTextPayload(), Audience.USERS)
            withTimeout(5.seconds) { while (remoteTor !in tor.openSessionCalls) yield() }
            delay(300.milliseconds)
            assertEquals(0, tor.sendsExcludingHeartbeat().size, "no link yet: nothing dialed by the outbox")

            tor.setSessionState(remoteTor, SessionPhase.CONNECTED)
            withTimeout(5.seconds) { tor.awaitMessageSendCount(1) }
            assertTrue(
                tor.sendsExcludingHeartbeat().any { it.first == remoteTor },
                "the message goes once the link is up",
            )
        } finally {
            router.stop()
        }
    }

    @Test
    fun unconfirmedMessage_linkReplacedWhileStillOpen_goesAgainAtOnce() = runBlocking {
        val tor = RecordingTorTransport(TorEndpoint("self.onion", 80))
        tor.setSessionState(remoteTor, SessionPhase.CONNECTED, connection = 1)
        val router = router(tor)
        router.start()
        try {
            router.messages.sendMessage(account, sampleTextPayload(), Audience.USERS)
            withTimeout(5.seconds) { tor.awaitMessageSendCount(1) }

            tor.setSessionState(remoteTor, SessionPhase.CONNECTED, connection = 2)
            withTimeout(5.seconds) { tor.awaitMessageSendCount(2) }
        } finally {
            router.stop()
        }
    }

    @Test
    fun webRtcLinkKeeper_freshPeers_opensSessionsToUsersButNeverToRelays() = runBlocking {
        val relayPeer = PeerId("linksrelaycccccccccccccccccccccccccccccccccccccccccccccccccccccccccc")
        val relayTor = TorEndpoint("relay.onion", 80)
        val tor = RecordingTorTransport(TorEndpoint("self.onion", 80))
        val webRtc = RecordingWebRtcTransport()
        val router = defaultRouterUnderTest(
            tor = tor,
            webRtc = webRtc,
            identity = FakeIdentityResolverForRouter(
                localDevice = DeviceIdentity(
                    deviceId = localPeer,
                    signingKey = SigningPublicKey(byteArrayOf(1)),
                    encryptionKey = EncryptionPublicKey(byteArrayOf(2)),
                ),
                peersByAccount = mapOf(account to listOf(remotePeer, relayPeer)),
                torByPeer = mutableMapOf(remotePeer to remoteTor, relayPeer to relayTor),
                relayDevices = setOf(relayPeer),
            ),
            clock = FakeClock(epochSeconds(now)),
            routerConfig = RouterConfig(retryLoopMaxIdlePoll = 1.seconds, linkKeeperRecheckInterval = 100.milliseconds),
        )
        router.start()
        try {
            // Both just pinged: surely online and fresh, the keeper's own test for an expensive open.
            tor.tryEmitIncoming(inboundSystem(ping(), link = null))
            tor.tryEmitIncoming(inboundSystem(ping(), link = null, source = relayPeer, from = relayTor))
            withTimeout(5.seconds) { while (remotePeer !in webRtc.openSessionCalls) yield() }
            delay(500.milliseconds)
            assertTrue(relayPeer !in webRtc.openSessionCalls, "a relay has no direct path")
        } finally {
            router.stop()
        }
    }
}
