package org.yapyap.routing.router

import kotlinx.coroutines.flow.MutableStateFlow
import org.yapyap.crypto.e2ee.testTransportLimits
import org.yapyap.crypto.identity.LocalIdentity
import org.yapyap.protection.service.EnvelopeProtections
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.routing.link.TorPeerSessions
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.transport.tor.RecordingTorTransport
import org.yapyap.transport.tor.transport.TorTransport
import org.yapyap.transport.webrtc.RecordingWebRtcTransport
import org.yapyap.transport.webrtc.transport.WebRtcTransport
import kotlin.time.Clock

internal const val TEST_CHUNK_BYTES = 220 * 1024

/** A [RoutingContext] over recording transports, with every endpoint [identity] knows already bound. */
internal fun testRoutingContext(
    identity: FakeIdentities,
    tor: TorTransport = RecordingTorTransport(),
    webRtc: WebRtcTransport = RecordingWebRtcTransport(),
    clock: Clock = FakeClock(epochSeconds(10_000)),
    routerConfig: RouterConfig = RouterConfig(),
    protections: EnvelopeProtections = passthroughProtections(),
    fileChunkSize: Int = TEST_CHUNK_BYTES,
    /** Who is known and reachable to whom, where a test needs the real store's rules for it. */
    devices: DeviceDirectory = identity,
): RoutingContext = buildRoutingContext(
    identity, identity.localDeviceId, identity.knownTorEndpoints, tor, webRtc, clock, routerConfig, protections, fileChunkSize,
    devices,
)

/** The one place a test's [RoutingContext] is put together, whatever stands in for the identity ports. */
internal fun <I> buildRoutingContext(
    identity: I,
    localDeviceId: PeerId,
    knownTorEndpoints: Map<PeerId, TorEndpoint>,
    tor: TorTransport,
    webRtc: WebRtcTransport,
    clock: Clock,
    routerConfig: RouterConfig,
    protections: EnvelopeProtections,
    fileChunkSize: Int = TEST_CHUNK_BYTES,
    devices: DeviceDirectory = identity,
): RoutingContext where I : LocalIdentity, I : DeviceDirectory, I : DeviceRouteStore = RoutingContext(
    localIdentity = identity,
    localDeviceId = localDeviceId,
    devices = devices,
    torTransport = tor,
    webRtcTransport = webRtc,
    torPeers = boundTorPeers(identity, tor, knownTorEndpoints),
    transportLimits = testTransportLimits(),
    fileLimits = FileLimits(
        chunkSizeBytes = fileChunkSize,
        largeFileFrameBytes = fileChunkSize,
        maxSealBytes = 64 * 1024,
    ),
    envelopeProtections = protections,
    clock = clock,
    routerConfig = MutableStateFlow(routerConfig),
)

/**
 * [TorPeerSessions] over [tor] with the [endpoints] already bound, as the link keeper's dials would bind them: the
 * recording transports report a session to any endpoint without a dial, so nothing else would bind it.
 */
internal fun boundTorPeers(routes: DeviceRouteStore, tor: TorTransport, endpoints: Map<PeerId, TorEndpoint>): TorPeerSessions =
    TorPeerSessions(routes, tor).apply { endpoints.forEach { (peer, endpoint) -> bind(peer, endpoint) } }

internal fun testTorPeers(identity: FakeIdentities, tor: TorTransport): TorPeerSessions =
    boundTorPeers(identity, tor, identity.knownTorEndpoints)
