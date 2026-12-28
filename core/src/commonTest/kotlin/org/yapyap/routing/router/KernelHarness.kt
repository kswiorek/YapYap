package org.yapyap.routing.router

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import org.yapyap.protection.service.EnvelopeProtections
import org.yapyap.protocol.PacketType
import org.yapyap.routing.inbound.InboundEnvelopeHandler
import org.yapyap.routing.inbound.InboundEnvelopeProcessor
import org.yapyap.routing.message.MessagePullProcessor
import org.yapyap.routing.message.MessageService
import org.yapyap.routing.message.port.ReadStateIntake
import org.yapyap.routing.message.port.SpaceOfferIntake
import org.yapyap.routing.message.port.SyncPayloadProvider
import org.yapyap.routing.policy.DefaultSyncPeerPolicy
import org.yapyap.routing.policy.NoRelaySelection
import org.yapyap.routing.policy.RelaySelectionPolicy
import org.yapyap.routing.policy.SyncPeerPolicy
import org.yapyap.routing.presence.PingProvider
import org.yapyap.routing.store.SyncAttemptStore
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.testfixtures.TestStores
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.transport.tor.RecordingTorTransport
import org.yapyap.transport.webrtc.RecordingWebRtcTransport
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * One device's routing kernel over [stores], for tests of a single part: the parts a test does not build come with it,
 * the part under test is built on them. For the whole router see [RouterHarness].
 */
internal class KernelHarness(
    val identity: FakeIdentities,
    private val stores: TestStores,
    val tor: RecordingTorTransport = RecordingTorTransport(),
    val webRtc: RecordingWebRtcTransport = RecordingWebRtcTransport(),
    val clock: Clock = FakeClock(epochSeconds(10_000)),
    config: RouterConfig = RouterConfig(),
    protections: EnvelopeProtections = passthroughProtections(),
    relaySelection: RelaySelectionPolicy = NoRelaySelection,
    fileChunkSize: Int = TEST_CHUNK_BYTES,
) {
    val ctx = testRoutingContext(identity, tor, webRtc, clock, config, protections, fileChunkSize)
    val outbox = RecordingPacketOutbox(stores.outbox)
    val dedup = RecordingPacketDeduplicator(stores.deduplicator)

    private val kernel = RoutingKernel(ctx, outbox, dedup, relaySelection)
    val registry get() = kernel.registry
    val availabilityStore get() = kernel.availabilityStore
    val systemSender get() = kernel.systemSender
    val processor get() = kernel.outboxProcessor
    val torLinkKeeper get() = kernel.torLinkKeeper
    val webRtcLinkKeeper get() = kernel.webRtcLinkKeeper
    val messenger get() = kernel.messenger
    val pushWakes get() = kernel.pushWakes

    fun messageService(
        syncProvider: SyncPayloadProvider = FakeSyncPayloadProvider(),
        spaceOffers: SpaceOfferIntake? = null,
        readStates: ReadStateIntake? = null,
    ) = MessageService(
        ctx = ctx,
        lifecycle = RouterLifecycle().apply { markStarted() },
        outboxProcessor = processor,
        systemSender = systemSender,
        syncAttemptStore = stores.syncAttempts,
        syncProvider = syncProvider,
        spaceOffers = spaceOffers,
        readStates = readStates,
        peerPolicy = DefaultSyncPeerPolicy(ctx),
        maxIdlePoll = MutableStateFlow(1.seconds),
        torLinkKeeper = torLinkKeeper,
        webRtcLinkKeeper = webRtcLinkKeeper,
        frontiers = emptyFlow(),
        pushWakes = pushWakes,
        packetDeduplicator = dedup,
    )

    fun pullProcessor(
        syncs: SyncPayloadProvider,
        attempts: SyncAttemptStore = stores.syncAttempts,
        peerPolicy: SyncPeerPolicy = DefaultSyncPeerPolicy(ctx),
        maxIdlePoll: Duration = 1.seconds,
    ) = MessagePullProcessor(
        ctx = ctx,
        attempts = attempts,
        syncs = syncs,
        envelopes = messenger,
        outboxProcessor = processor,
        peerPolicy = peerPolicy,
        maxIdlePoll = MutableStateFlow(maxIdlePoll),
        linkKeeper = torLinkKeeper,
    )

    fun inboundProcessor(handlers: Map<PacketType, InboundEnvelopeHandler>) = InboundEnvelopeProcessor(
        ctx = ctx,
        systemSender = systemSender,
        routes = identity,
        packetDeduplicator = dedup,
        handlers = handlers,
        outboxProcessor = processor,
        peerAvailabilityRegistry = registry,
        pingProvider = PingProvider(ctx, ctx.routerConfig, FakeFrontierSnapshotProvider(), systemSender, registry),
    )
}
