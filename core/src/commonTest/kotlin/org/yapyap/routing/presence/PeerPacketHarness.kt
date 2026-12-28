package org.yapyap.routing.presence

import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestScope
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.routing.call.CallHandles
import org.yapyap.routing.call.CallMediaRouter
import org.yapyap.routing.call.CallPresenceService
import org.yapyap.routing.call.port.CallPresenceSnapshotProvider
import org.yapyap.routing.message.port.FrontierSnapshotProvider
import org.yapyap.routing.router.FakeFrontierSnapshotProvider
import org.yapyap.routing.router.KernelHarness
import org.yapyap.routing.router.RouterConfig
import org.yapyap.routing.router.RouterLifecycle
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.testfixtures.TestStores
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.testfixtures.virtualClock
import org.yapyap.transport.webrtc.types.WebRtcSessionPhase
import org.yapyap.transport.webrtc.types.WebRtcSessionState

/**
 * One device's presence and call parts over a [KernelHarness], for the packets devices send each other about being
 * online and in calls. Time is the test scheduler's.
 */
internal class PeerPacketHarness(
    scope: TestScope,
    stores: TestStores,
    devices: Map<AccountId, List<PeerId>>,
    relays: Set<PeerId> = emptySet(),
    torEndpoints: Map<PeerId, TorEndpoint> = emptyMap(),
) {
    val identity = FakeIdentities(
        localDeviceId = LOCAL_DEVICE,
        localAccountId = LOCAL_ACCOUNT,
        devices = devices,
        torEndpoints = torEndpoints,
    ).also { it.relayDevices += relays }
    val clock = scope.virtualClock(epochSeconds(10_000))
    private val kernel = KernelHarness(identity, stores, clock = clock)
    val ctx get() = kernel.ctx
    val tor get() = kernel.tor
    val webRtc get() = kernel.webRtc
    val registry get() = kernel.registry
    val pushWakes get() = kernel.pushWakes

    val handles = CallHandles()
    val media = CallMediaRouter(ctx, handles, kernel.webRtcLinkKeeper)

    fun callPresence(snapshots: CallPresenceSnapshotProvider) = CallPresenceService(
        ctx,
        RouterLifecycle().apply { markStarted() },
        kernel.systemSender,
        snapshots,
        handles,
        media,
        pushWakes,
    )

    fun pingProvider(
        frontiers: FrontierSnapshotProvider = FakeFrontierSnapshotProvider(),
        config: StateFlow<RouterConfig> = ctx.routerConfig,
    ) = PingProvider(ctx, config, frontiers, kernel.systemSender, registry)

    fun presence() = PresenceService(
        ctx = ctx,
        lifecycle = RouterLifecycle(),
        peerAvailabilityRegistry = registry,
        peerAvailabilityStore = kernel.availabilityStore,
        linkKeepers = emptyList(),
        pingProvider = pingProvider(),
        syncing = flowOf(false),
        delivering = flowOf(false),
    )

    /** Brings the WebRTC link to [peer] up the way the real transport does: channel open, then CONNECTED. */
    fun openLink(peer: PeerId) {
        webRtc.simulateEnvelopeChannelOpen(peer)
        webRtc.setSessionState(WebRtcSessionState(peer, WebRtcSessionPhase.CONNECTED))
    }

    companion object {
        val LOCAL_DEVICE = PeerId("presencelocaldevice")
        val LOCAL_ACCOUNT = AccountId("presence-local-account")
    }
}
