package org.yapyap.routing.router

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import org.yapyap.routing.link.LinkKeeper
import org.yapyap.routing.link.StaleLookups
import org.yapyap.routing.message.OutboundMessenger
import org.yapyap.routing.outbound.EnvelopeDispatcher
import org.yapyap.routing.outbound.OutboxProcessor
import org.yapyap.routing.outbound.SystemSender
import org.yapyap.routing.policy.LinkPreferencePolicy
import org.yapyap.routing.policy.NoRelaySelection
import org.yapyap.routing.policy.RelaySelectionPolicy
import org.yapyap.routing.presence.FakePeerAvailabilityStore
import org.yapyap.routing.presence.PeerAvailabilityRegistry
import org.yapyap.routing.store.PacketDeduplicator
import org.yapyap.routing.store.PacketOutbox
import org.yapyap.testfixtures.RecordingPushWakes
import kotlin.time.Duration

/**
 * The router's kernel (outbox, link keepers, sends) wired over [ctx] as [DefaultRouter] wires it. The keepers open
 * nothing, and nothing runs until a test starts it.
 */
internal class RoutingKernel(
    val ctx: RoutingContext,
    packetOutbox: PacketOutbox,
    dedup: PacketDeduplicator,
    relaySelection: RelaySelectionPolicy = NoRelaySelection,
    maxIdlePoll: Duration = ctx.routerConfig.value.retryLoopMaxIdlePoll,
) {
    val availabilityStore = FakePeerAvailabilityStore()
    val registry = PeerAvailabilityRegistry(ctx.clock, ctx.routerConfig, availabilityStore)
    val dispatcher = EnvelopeDispatcher(ctx)
    val policy = LinkPreferencePolicy(ctx.routerConfig)
    val systemSender = SystemSender(ctx, policy, dispatcher, dedup)
    val torLinkKeeper = LinkKeeper(
        name = "Tor-test",
        sessions = ctx.torPeers,
        targets = { emptyList() },
        ready = flowOf(false),
        config = MutableStateFlow(ctx.routerConfig.value.torLinkKeeperConfig),
        clock = ctx.clock,
    )
    val webRtcLinkKeeper = LinkKeeper(
        name = "WebRTC-test",
        sessions = ctx.webRtcTransport,
        targets = { emptyList() },
        ready = flowOf(false),
        config = MutableStateFlow(ctx.routerConfig.value.webrtcLinkKeeperConfig),
        clock = ctx.clock,
    )
    val outboxProcessor = OutboxProcessor(
        ctx = ctx,
        dispatcher = dispatcher,
        transportPolicy = policy,
        packetOutbox = packetOutbox,
        maxIdlePoll = MutableStateFlow(maxIdlePoll),
        peerAvailabilityRegistry = registry,
        linkKeeper = torLinkKeeper,
        staleLookups = StaleLookups(ctx, registry),
        relaySelection = relaySelection,
    )
    val pushWakes = RecordingPushWakes()
    val messenger = OutboundMessenger(
        ctx,
        outboxProcessor = outboxProcessor,
        webRtcLinks = webRtcLinkKeeper,
        pushWakes = pushWakes,
    )
}
