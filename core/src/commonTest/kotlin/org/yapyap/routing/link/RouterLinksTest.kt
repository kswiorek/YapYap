package org.yapyap.routing.link

import kotlinx.coroutines.test.runCurrent
import org.yapyap.protection.sampleTextPayload
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.PacketType
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.BinaryEnvelope
import org.yapyap.protocol.envelopes.SystemPayload
import org.yapyap.routing.router.Audience
import org.yapyap.routing.router.RouterConfig
import org.yapyap.routing.router.RouterEnvironment
import org.yapyap.routing.router.RouterHarness
import org.yapyap.routing.router.routerTest
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.transport.session.SessionPhase
import org.yapyap.transport.tor.RecordingTorTransport
import org.yapyap.transport.tor.TorIncomingEnvelope
import org.yapyap.transport.tor.TorLinkId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

/** How the router uses links: adopting inbound Tor streams, replying on them, waiting for them. */
class RouterLinksTest {

    private val localPeer = PeerId("linkslocalaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
    private val remotePeer = PeerId("linksremotebbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")
    private val remoteTor = TorEndpoint("remote.onion", 80)
    private val account = AccountId("links-account")
    private val now = 10_000L

    private fun harness(
        env: RouterEnvironment,
        peers: Map<PeerId, TorEndpoint> = mapOf(remotePeer to remoteTor),
        relays: Set<PeerId> = emptySet(),
        config: RouterConfig = RouterConfig(),
    ) = RouterHarness(
        identity = FakeIdentities(
            localDeviceId = localPeer,
            devices = mapOf(account to peers.keys.toList()),
            torEndpoints = peers,
        ).also { it.relayDevices += relays },
        env = env,
        tor = RecordingTorTransport(TorEndpoint("self.onion", 80)),
        config = config,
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
    fun authenticatedPingOnAStream_adoptsItAsThePeersLink() = routerTest { env ->
        val h = harness(env)
        h.running {
            h.tor.tryEmitIncoming(inboundSystem(ping(), link = TorLinkId(7)))
            h.tor.awaitAdoptions()

            assertEquals(listOf(TorLinkId(7) to remoteTor), h.tor.adoptCalls)
        }
    }

    /**
     * How often lookups are refreshed for one failed open to [remotePeer]. The keeper's next open shows that it has
     * handled the failure.
     */
    private fun refreshesAfterFailedOpen(lookupMayBeStale: Boolean, online: Boolean): Int {
        var refreshes = -1
        routerTest { env ->
            val h = harness(env)
            h.tor.unlinkedEndpoints += remoteTor
            h.running {
                if (online) {
                    h.tor.tryEmitIncoming(inboundSystem(ping(), link = TorLinkId(7)))
                    h.tor.awaitAdoptions()
                }
                h.tor.awaitOpenSessions(remoteTor)
                // An open counts as failed only once it was seen under way.
                h.tor.setSessionState(remoteTor, SessionPhase.NEGOTIATING)
                runCurrent()
                h.tor.setSessionState(remoteTor, SessionPhase.FAILED, "dial failed", lookupMayBeStale = lookupMayBeStale)
                h.tor.awaitOpenSessions(remoteTor, 2)
                refreshes = h.tor.refreshOnionLookupsCalls
            }
        }
        return refreshes
    }

    @Test
    fun failedOpen_toAnOnlinePeer_refreshesTheLookup() {
        assertEquals(1, refreshesAfterFailedOpen(lookupMayBeStale = true, online = true))
    }

    @Test
    fun failedOpen_toAPeerNotKnownOnline_orForAnotherReason_keepsTheLookup() {
        assertEquals(0, refreshesAfterFailedOpen(lookupMayBeStale = true, online = false), "not known online")
        assertEquals(0, refreshesAfterFailedOpen(lookupMayBeStale = false, online = true), "another reason")
    }

    @Test
    fun otherAuthenticatedTraffic_doesNotAdoptTheStream() = routerTest { env ->
        val h = harness(env)
        h.running {
            h.tor.tryEmitIncoming(
                inboundSystem(SystemPayload.PacketAck(Uuid.random(), PacketType.MESSAGE), link = TorLinkId(7)),
            )
            // Inbound packets are handled in order: once the ping's stream is adopted, the ACK was seen.
            h.tor.tryEmitIncoming(inboundSystem(ping(), link = TorLinkId(8)))
            h.tor.awaitAdoptions()

            assertEquals(listOf(TorLinkId(8) to remoteTor), h.tor.adoptCalls, "only a ping proves who dialed the stream")
        }
    }

    @Test
    fun dispositions_goBackOnTheStreamThePacketArrivedOn() = routerTest { env ->
        val h = harness(env)
        h.running {
            // Expired on arrival: answered with a NACK, which must ride the arrival stream.
            h.tor.tryEmitIncoming(
                inboundSystem(ping(), link = TorLinkId(9), expiresAt = now - 1, dispositionRequested = true),
            )
            h.tor.awaitSends()
            val nackIndex = h.tor.sends.indexOfFirst { (_, envelope) ->
                envelope.packetType == PacketType.SYSTEM &&
                        SystemPayload.decode(envelope.routingHeader) is SystemPayload.PacketNack
            }
            assertEquals(TorLinkId(9), h.tor.sendVias[nackIndex])
        }
    }

    @Test
    fun messageToAnUnlinkedPeer_waitsForTheLink_thenGoesAtOnce() = routerTest { env ->
        val h = harness(env)
        h.tor.unlinkedEndpoints += remoteTor
        h.running {
            h.router.messages.sendMessage(account, sampleTextPayload(), Audience.USERS)
            h.tor.awaitOpenSessions(remoteTor)
            h.outbox.awaitDeferred(h.outbox.awaitEnqueued().packetId)
            assertEquals(0, h.tor.sendsExcludingHeartbeat().size, "no link yet: nothing dialed by the outbox")

            h.tor.setSessionState(remoteTor, SessionPhase.CONNECTED)

            assertEquals(remoteTor, h.tor.awaitSends().first().first, "the message goes once the link is up")
        }
    }

    @Test
    fun unconfirmedMessage_linkReplacedWhileStillOpen_goesAgainAtOnce() = routerTest { env ->
        val h = harness(env)
        h.tor.setSessionState(remoteTor, SessionPhase.CONNECTED, connection = 1)
        h.running {
            h.router.messages.sendMessage(account, sampleTextPayload(), Audience.USERS)
            h.tor.awaitSends(1)

            h.tor.setSessionState(remoteTor, SessionPhase.CONNECTED, connection = 2)

            h.tor.awaitSends(2)
        }
    }

    @Test
    fun torLinkKeeper_morePeersThanSlots_dialsThePeerSeenLastFirst() = routerTest { env ->
        val neverSeen = PeerId("linksneverrrccccccccccccccccccccccccccccccccccccccccccccccccccccccc")
        val seenLongAgo = PeerId("linkslongagodddddddddddddddddddddddddddddddddddddddddddddddddddddddd")
        val peers = mapOf(
            neverSeen to TorEndpoint("never.onion", 80),
            seenLongAgo to TorEndpoint("longago.onion", 80),
            remotePeer to remoteTor,
        )
        // One slot, and the recording transport never finishes an open: only the first dial is seen.
        val h = harness(env, peers, config = RouterConfig(torLinkMaxConcurrentOpens = 1))
        h.tor.unlinkedEndpoints += peers.values
        h.availability.updateReliability(seenLongAgo, 1.0, epochSeconds(now - 5_000))
        h.availability.updateReliability(remotePeer, 0.1, epochSeconds(now - 1_000))
        h.running {
            h.tor.awaitOpenSessions(remoteTor)
            assertEquals(listOf(remoteTor), h.tor.openSessionCalls)
        }
    }

    @Test
    fun webRtcLinkKeeper_freshPeers_opensSessionsToUsersButNeverToRelays() = routerTest { env ->
        val relayPeer = PeerId("linksrelaycccccccccccccccccccccccccccccccccccccccccccccccccccccccccc")
        val relayTor = TorEndpoint("relay.onion", 80)
        val laterPeer = PeerId("linkslaterdddddddddddddddddddddddddddddddddddddddddddddddddddddddddd")
        val laterTor = TorEndpoint("later.onion", 80)
        val h = harness(
            env,
            peers = mapOf(relayPeer to relayTor, remotePeer to remoteTor, laterPeer to laterTor),
            relays = setOf(relayPeer),
            // Room for all three opens at once: the recording transport never finishes one.
            config = RouterConfig(webrtcLinkMaxConcurrentOpens = 3),
        )
        h.running {
            // Just pinged: surely online and fresh, the keeper's own test for an expensive open.
            h.tor.tryEmitIncoming(inboundSystem(ping(), link = null, source = relayPeer, from = relayTor))
            h.tor.tryEmitIncoming(inboundSystem(ping(), link = null))
            h.webRtc.awaitOpenSession(remotePeer)
            // A later pass of the keeper, well after the one that could have taken the relay.
            h.tor.tryEmitIncoming(inboundSystem(ping(), link = null, source = laterPeer, from = laterTor))
            h.webRtc.awaitOpenSession(laterPeer)

            assertTrue(relayPeer !in h.webRtc.openSessionCalls, "a relay has no direct path")
        }
    }
}
