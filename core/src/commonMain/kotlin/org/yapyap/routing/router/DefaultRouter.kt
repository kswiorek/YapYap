package org.yapyap.routing.router

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.protocol.PacketType
import org.yapyap.routing.bootstrap.BootstrapService
import org.yapyap.routing.call.CallHandles
import org.yapyap.routing.call.CallMediaRouter
import org.yapyap.routing.call.CallPresenceService
import org.yapyap.routing.call.port.CallPresenceSnapshotProvider
import org.yapyap.routing.file.FileService
import org.yapyap.routing.file.port.FileCarrier
import org.yapyap.routing.file.port.FileIngestPort
import org.yapyap.routing.file.port.FilePlaintextSource
import org.yapyap.routing.file.port.FileRequestSource
import org.yapyap.routing.inbound.InboundEnvelopeProcessor
import org.yapyap.routing.inbound.SignalInboundHandler
import org.yapyap.routing.inbound.SystemInboundHandler
import org.yapyap.routing.link.LinkKeeper
import org.yapyap.routing.link.StaleLookups
import org.yapyap.routing.message.MessageService
import org.yapyap.routing.message.port.FrontierSnapshotProvider
import org.yapyap.routing.message.port.ReadStateIntake
import org.yapyap.routing.message.port.SpaceOfferIntake
import org.yapyap.routing.message.port.SyncPayloadProvider
import org.yapyap.routing.outbound.EnvelopeDispatcher
import org.yapyap.routing.outbound.OutboxProcessor
import org.yapyap.routing.outbound.SystemSender
import org.yapyap.routing.outbound.WebRtcSignaler
import org.yapyap.routing.own.OwnDeviceService
import org.yapyap.routing.policy.DefaultRelaySelectionPolicy
import org.yapyap.routing.policy.DefaultSyncPeerPolicy
import org.yapyap.routing.policy.LinkPreferencePolicy
import org.yapyap.routing.policy.OutboundPolicy
import org.yapyap.routing.presence.PeerAvailabilityRegistry
import org.yapyap.routing.presence.PingProvider
import org.yapyap.routing.presence.PresenceService
import org.yapyap.routing.push.DefaultPushGatewayService
import org.yapyap.routing.push.DefaultPushWakes
import org.yapyap.routing.push.port.PushGatewayCredentialsProvider
import org.yapyap.routing.store.FileIncomingStore
import org.yapyap.routing.store.FilePullAttemptStore
import org.yapyap.routing.store.FileSealStore
import org.yapyap.routing.store.FileTransferStore
import org.yapyap.routing.store.OutboxTag
import org.yapyap.routing.store.PacketDeduplicator
import org.yapyap.routing.store.PacketOutbox
import org.yapyap.routing.store.PeerAvailabilityStore
import org.yapyap.routing.store.SyncAttemptStore
import org.yapyap.transport.push.FcmClient
import org.yapyap.transport.push.WebPushClient
import org.yapyap.transport.tor.TorSessionState
import org.yapyap.transport.tor.backend.TorHealth
import org.yapyap.transport.tor.backend.TorPublishState
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Instant

/**
 * The routing layer's composition root and lifecycle. Builds the shared kernel (links, outbox,
 * inbound pipeline, policies), the five services and the two push components, and starts/stops
 * them in dependency order.
 * Everything concern-specific lives in its service; everything here serves at least two.
 *
 * Takes the ambient world ([RoutingContext], built by the composition root) plus the stores
 * routing owns and the ports the orchestrator implements. The assembly stays here, not in
 * wiring: it is routing's own knowledge (which kernel parts each service uses, how outcomes and
 * link reactions are routed). The kernel is built first and the services on top of it; nothing
 * in the kernel refers back to a service.
 */
internal class DefaultRouter(
    /** Who we are, the device world, transports and live links, sealing, time and rules. */
    private val ctx: RoutingContext,
    val transportPolicy: OutboundPolicy = LinkPreferencePolicy(ctx.routerConfig),
    // Routing-owned stores crossing in from the DB.
    private val routes: DeviceRouteStore,
    private val packetDeduplicator: PacketDeduplicator,
    private val packetOutbox: PacketOutbox,
    private val peerAvailabilityStore: PeerAvailabilityStore,
    private val syncAttemptStore: SyncAttemptStore,
    // Content the orchestrator supplies to the message pull path and pings.
    syncPayloadProvider: SyncPayloadProvider,
    private val frontierSnapshotProvider: FrontierSnapshotProvider,
    // Where received space offers are stored; null on a node that takes none (headless), which declines them.
    spaceOffers: SpaceOfferIntake?,
    readStates: ReadStateIntake?,
    // This device's own call presence, sent to a device when a link to it comes up.
    callPresenceSnapshotProvider: CallPresenceSnapshotProvider,
    // File orchestrator ports (content out, content in, request/serve policy).
    fileIngest: FileIngestPort,
    fileRequests: FileRequestSource,
    filePlaintext: FilePlaintextSource,
    // File stores routing owns.
    fileSealStore: FileSealStore,
    fileTransferStore: FileTransferStore,
    fileIncomingStore: FileIncomingStore,
    filePullAttemptStore: FilePullAttemptStore,
    // Push (docs/modules/mobile/push-notifications.md): the HTTP senders, and the gateway's secret.
    fcm: FcmClient,
    webPush: WebPushClient,
    pushGatewayCredentials: PushGatewayCredentialsProvider,
    /** Where the router's own coroutines run. */
    coroutineContext: CoroutineContext = Dispatchers.Default,
) : Router {

    private val scope = CoroutineScope(coroutineContext + SupervisorJob())
    private val lifecycle = RouterLifecycle()

    private val retryLoopMaxIdlePollSeconds: StateFlow<Duration> = ctx.routerConfig
        .map { it.retryLoopMaxIdlePoll }
        .stateIn(scope, SharingStarted.Eagerly, ctx.routerConfig.value.retryLoopMaxIdlePoll)

    // --- kernel -------------------------------------------------------------------------

    /**
     * Whether links can be opened at all, for both keepers: Tor carries Tor links and the
     * signaling of every WebRTC open, so without a ready Tor a WebRTC open can only fail.
     */
    private val torReady: Flow<Boolean> = ctx.torTransport.health.map { it == TorHealth.Ready }

    /**
     * Tor reached our own onion: on start, and again after every network change or wake-up, when [torReady] can stay
     * true all the while. For both keepers, as [torReady].
     */
    private val torWorksAgain: Flow<TorPublishState> =
        ctx.torTransport.publishState.filter { it == TorPublishState.PUBLISHED }

    private val envelopeDispatcher = EnvelopeDispatcher(ctx)
    private val systemSender = SystemSender(ctx, transportPolicy, envelopeDispatcher, packetDeduplicator)

    private val peerAvailabilityRegistry = PeerAvailabilityRegistry(
        clock = ctx.clock,
        routerConfig = ctx.routerConfig,
        store = peerAvailabilityStore,
    )

    /** For the Tor link keeper's dials and the outbox's own (bootstrap targets, which no keeper dials). */
    private val staleLookups = StaleLookups(ctx, peerAvailabilityRegistry)

    private val pingProvider = PingProvider(
        ctx = ctx,
        config = ctx.routerConfig,
        frontierSnapshotProvider = frontierSnapshotProvider,
        systemSender = systemSender,
        peerAvailabilityRegistry = peerAvailabilityRegistry,
    )

    /**
     * Keeps a Tor link open to every active peer, so sends, pings and replies ride an open
     * stream instead of dialing. Its WebRTC counterpart ([webRtcLinkKeeper]) is the same class
     * with a guarded target set. The peers seen last come first: only so many are dialed at once, an offline one takes
     * long to fail, and whoever just woke this device was most likely online lately.
     */
    private val torLinkKeeper: LinkKeeper = LinkKeeper(
        name = "Tor",
        sessions = ctx.torPeers,
        targets = {
            ctx.devices.getAllActiveDeviceIds(Audience.EVERYONE)
                .filter { it != ctx.localDeviceId }
                .sortedByDescending { peerAvailabilityRegistry.lastSeen(it) ?: Instant.DISTANT_PAST }
        },
        ready = torReady,
        config = ctx.routerConfig
            .map { it.torLinkKeeperConfig }
            .stateIn(scope, SharingStarted.Eagerly, ctx.routerConfig.value.torLinkKeeperConfig),
        worksAgain = torWorksAgain,
        clock = ctx.clock,
        onOpened = { peer ->
            // Their app accepted our stream: they're up. The ping carries our frontiers
            // (sync on connect) and lets them adopt this stream as their link to us.
            peerAvailabilityRegistry.markReachable(peer, ctx.clock.now())
            pingProvider.pingPeer(peer)
        },
        onFailed = { peer, state ->
            peerAvailabilityRegistry.noteProbeAttempted(peer)
            if ((state as? TorSessionState)?.lookupMayBeStale == true) staleLookups.retryAfterFailedDial(peer) else null
        },
    )

    /**
     * The WebRTC counterpart of [torLinkKeeper]: same mechanism, different policy. An open is
     * expensive (Tor signaling round-trips plus ICE), so a peer becomes a target only when it is
     * surely online and we expect traffic — it sent us something within the freshness window.
     * Explicit intent (a large fetch, a call) bypasses the gate through [LinkKeeper.await].
     * There is no idle close: each transport owns its sessions' lifetime.
     */
    private val webRtcLinkKeeper: LinkKeeper = LinkKeeper(
        name = "WebRTC",
        sessions = ctx.webRtcTransport,
        targets = {
            val now = ctx.clock.now()
            val freshness = ctx.routerConfig.value.proactiveSessionFreshness
            // Relays have no direct path (docs/modules/headless/plan.md §4): never spend signaling on them.
            ctx.devices.getAllActiveDeviceIds(Audience.USERS).filter { peer ->
                peer != ctx.localDeviceId &&
                        peerAvailabilityRegistry.isOnline(peer) &&
                        peerAvailabilityRegistry.lastSeen(peer)?.let { now - it < freshness } == true
            }
        },
        // Signaling rides Tor, and no direct link forms on a network with no usable candidate.
        // Not probed yet counts as ready: the probe only ever takes readiness away.
        ready = combine(torReady, ctx.webRtcTransport.reachability) { tor, probe ->
            tor && directLinkStatus(probe) != DirectLinkStatus.UNAVAILABLE
        },
        config = ctx.routerConfig
            .map { it.webrtcLinkKeeperConfig }
            .stateIn(scope, SharingStarted.Eagerly, ctx.routerConfig.value.webrtcLinkKeeperConfig),
        worksAgain = torWorksAgain,
        clock = ctx.clock,
    )
    private val relaySelectionPolicy = DefaultRelaySelectionPolicy(
        ctx = ctx,
        peerAvailabilityRegistry = peerAvailabilityRegistry,
        routerConfig = ctx.routerConfig,
    )
    private val peerPolicy = DefaultSyncPeerPolicy(ctx)

    private val outboxProcessor: OutboxProcessor = OutboxProcessor(
        ctx = ctx,
        dispatcher = envelopeDispatcher,
        transportPolicy = transportPolicy,
        packetOutbox = packetOutbox,
        maxIdlePoll = retryLoopMaxIdlePollSeconds,
        peerAvailabilityRegistry = peerAvailabilityRegistry,
        linkKeeper = torLinkKeeper,
        staleLookups = staleLookups,
        relaySelection = relaySelectionPolicy,
    )

    /** This device as a push provider, for members' wakes and its own. */
    private val pushGatewayService = DefaultPushGatewayService(ctx, fcm, webPush, pushGatewayCredentials)

    /** Gets phones woken by push for user-visible messages and ringing calls. */
    private val pushWakes = DefaultPushWakes(
        ctx = ctx,
        outbox = outboxProcessor,
        rows = packetOutbox,
        ownGateway = pushGatewayService,
        availability = peerAvailabilityRegistry,
        linkKeeper = torLinkKeeper,
        maxIdlePoll = retryLoopMaxIdlePollSeconds,
    )

    private val messageService = MessageService(
        ctx = ctx,
        lifecycle = lifecycle,
        outboxProcessor = outboxProcessor,
        systemSender = systemSender,
        syncAttemptStore = syncAttemptStore,
        syncProvider = syncPayloadProvider,
        spaceOffers = spaceOffers,
        readStates = readStates,
        peerPolicy = peerPolicy,
        maxIdlePoll = retryLoopMaxIdlePollSeconds,
        torLinkKeeper = torLinkKeeper,
        webRtcLinkKeeper = webRtcLinkKeeper,
        frontiers = pingProvider.frontiers,
        pushWakes = pushWakes,
        packetDeduplicator = packetDeduplicator,
    )

    private val bootstrapService = BootstrapService(
        ctx = ctx,
        lifecycle = lifecycle,
        outboxProcessor = outboxProcessor,
    )

    private val presenceService = PresenceService(
        ctx = ctx,
        lifecycle = lifecycle,
        peerAvailabilityRegistry = peerAvailabilityRegistry,
        peerAvailabilityStore = peerAvailabilityStore,
        linkKeepers = listOf(torLinkKeeper, webRtcLinkKeeper),
        pingProvider = pingProvider,
        syncing = messageService.syncing,
        delivering = combine(outboxProcessor.awaitingFirstAck, pushWakes.busy) { unconfirmed, waking -> unconfirmed || waking },
    )

    private val fileService = FileService(
        ctx = ctx,
        lifecycle = lifecycle,
        plaintext = filePlaintext,
        ingest = fileIngest,
        requests = fileRequests,
        sealStore = fileSealStore,
        transferStore = fileTransferStore,
        incomingStore = fileIncomingStore,
        pullAttempts = filePullAttemptStore,
        outboxProcessor = outboxProcessor,
        packetOutbox = packetOutbox,
        relaySelection = relaySelectionPolicy,
        peerPolicy = peerPolicy,
        webRtcLinkKeeper = webRtcLinkKeeper,
        torLinkKeeper = torLinkKeeper,
        maxIdlePoll = retryLoopMaxIdlePollSeconds,
    )

    private val webRtcSignaler = WebRtcSignaler(ctx, envelopeDispatcher)

    private val callHandles = CallHandles()
    private val callService = CallPresenceService(
        ctx,
        lifecycle,
        systemSender,
        callPresenceSnapshotProvider,
        callHandles,
        CallMediaRouter(ctx, callHandles, webRtcLinkKeeper),
        pushWakes,
    )

    private val ownDeviceService = OwnDeviceService(ctx, systemSender)

    /**
     * The services started once the transports are up, uniformly; those owning outbox traffic
     * are fed outcomes by the tag kinds they declare. Presence is not here: it starts before the
     * transports (see [start]).
     */
    private val services: List<RouterService> =
        listOf(messageService, bootstrapService, fileService, callService, pushWakes, ownDeviceService)

    private val outcomeServices: Map<OutboxTag.Kind, OutcomeConsumer> =
        services.filterIsInstance<OutcomeConsumer>().let { consumers ->
            consumers.flatMap { service -> service.outcomeTags.map { it to service } }.toMap()
                .also { require(it.size == consumers.sumOf { service -> service.outcomeTags.size }) { "Two services claim one outcome tag" } }
        }

    private val inboundEnvelopeProcessor = InboundEnvelopeProcessor(
        ctx = ctx,
        systemSender = systemSender,
        routes = routes,
        packetDeduplicator = packetDeduplicator,
        handlers = mapOf(
            PacketType.MESSAGE to messageService.inboundHandler,
            PacketType.SIGNAL to SignalInboundHandler(ctx),
            PacketType.FILE to fileService.inboundHandler,
            PacketType.SYSTEM to SystemInboundHandler(messageService, callService, pushGatewayService, ownDeviceService),
            PacketType.BOOTSTRAP to bootstrapService.inboundHandler,
        ),
        outboxProcessor = outboxProcessor,
        peerAvailabilityRegistry = peerAvailabilityRegistry,
        pingProvider = pingProvider,
    )

    private var started = false

    private var torIncomingJob: Job? = null
    private var webRtcIncomingEnvelopeJob: Job? = null
    private var webRtcSignalerJob: Job? = null
    private var torLinkKeeperJob: Job? = null
    private var webRtcLinkKeeperJob: Job? = null
    private var outboxRetryJob: Job? = null
    private var outboxOutcomeJob: Job? = null
    private var serviceJobs: List<Job> = emptyList()
    private var presenceJobs: List<Job> = emptyList()

    // --- services -----------------------------------------------------------------------

    override val messages: MessageCarrier get() = messageService
    override val bootstrap: BootstrapCarrier get() = bootstrapService
    override val presence: Presence get() = presenceService
    override val files: FileCarrier get() = fileService
    override val calls: CallCarrier get() = callService
    override val push: Push get() = pushWakes
    override val ownDevices: OwnDevices get() = ownDeviceService

    // --- lifecycle ----------------------------------------------------------------------

    override suspend fun start() {
        check(!started) { "Router is already started" }
        // Presence first: Tor's start runs through its bootstrap, and localTransportStatus must
        // mirror that progress while it does.
        presenceJobs = presenceService.runIn(scope)
        val torEndpoint = try {
            val endpoint = ctx.torTransport.start()
            ctx.webRtcTransport.start(ctx.localDeviceId)
            endpoint
        } catch (e: Exception) {
            presenceJobs.forEach { it.cancel() }
            presenceJobs = emptyList()
            ctx.webRtcTransport.stop()
            ctx.torTransport.stop()
            throw e
        }
        routes.upsertPeerTorEndpoint(deviceId = ctx.localDeviceId, torEndpoint = torEndpoint)
        lifecycle.markStarted()

        inboundEnvelopeProcessor.startDispositions(scope)
        webRtcSignalerJob = webRtcSignaler.runIn(scope)

        // Before the outbox runs: outcomes are not replayed. (The outbox subscribes to its own
        // link/online inputs in its runIn.)
        outboxOutcomeJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            outboxProcessor.outcomes.collect { outcome ->
                try {
                    routeOutcome(outcome)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppLog.error(
                        component = LogComponent.ROUTER,
                        event = LogEvent.OUTBOX_PROCESS_FAILED,
                        message = "Failed to route an outbox outcome",
                        throwable = e,
                        fields = mapOf("tag" to outcome.tag),
                    )
                }
            }
        }
        outboxRetryJob = outboxProcessor.runIn(scope)

        // Services (and the engine's start-time recovery) before inbound handling: a control
        // packet that arrives during a restart waits behind recovery instead of being dropped.
        serviceJobs = services.flatMap { it.runIn(scope) }

        torIncomingJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            ctx.torTransport.incoming.collect { inbound ->
                try {
                    inboundEnvelopeProcessor.handleTorInbound(inbound)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // One bad envelope never stops the collector; a JVM Error is not caught here.
                    AppLog.error(
                        component = LogComponent.ROUTER,
                        event = LogEvent.ENVELOPE_HANDLE_FAILED,
                        message = "Failed to handle inbound Tor envelope",
                        throwable = e,
                    )
                }
            }
        }

        webRtcIncomingEnvelopeJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            ctx.webRtcTransport.incomingEnvelopes.collect { inbound ->
                try {
                    inboundEnvelopeProcessor.handleWebRtcInbound(inbound)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // One bad envelope never stops the collector; a JVM Error is not caught here.
                    AppLog.error(
                        component = LogComponent.ROUTER,
                        event = LogEvent.ENVELOPE_HANDLE_FAILED,
                        message = "Failed to handle inbound WebRTC envelope",
                        throwable = e,
                    )
                }
            }
        }

        pingProvider.runIn(scope)
        peerAvailabilityRegistry.start(scope, ctx.localDeviceId)
        torLinkKeeperJob = torLinkKeeper.runIn(scope)
        webRtcLinkKeeperJob = webRtcLinkKeeper.runIn(scope)

        AppLog.info(
            component = LogComponent.ROUTER,
            event = LogEvent.STARTED,
            message = "Router started",
            fields = mapOf("torEndpoint" to torEndpoint.toString()),
        )
        started = true
    }

    override suspend fun stop() {
        if (!started) return
        handOverUnconfirmedMessages()
        val lastEndpoint = ctx.torTransport.localTorEndpoint
        lifecycle.markStopped()
        val dispositions = inboundEnvelopeProcessor.stopDispositions()

        torLinkKeeper.stop()
        webRtcLinkKeeper.stop()
        pingProvider.stop()
        peerAvailabilityRegistry.stop()
        ownDeviceService.stopTelling()
        // Bounded: logOff only goes to linked peers, but a stalled stream write
        // must still never burn the shutdown budget (and the UI-thread wait above
        // it) and starve the Tor stop below, orphaning the daemon. Peers expire
        // us via sweep regardless.
        runCatching {
            withTimeoutOrNull(ctx.routerConfig.value.logOffTimeout) { pingProvider.logOff() }
        }

        // Best-effort per transport: a failing WebRTC stop must never skip the
        // Tor stop and strand a live daemon (its data-dir lock breaks the next
        // launch). Mirrors the teardown discipline in enterResetRequired.
        runCatching { ctx.webRtcTransport.stop() }.onFailure { error ->
            AppLog.error(
                component = LogComponent.ROUTER,
                event = LogEvent.SESSION_FAILED,
                message = "WebRTC transport stop failed; continuing with Tor stop",
                throwable = error,
            )
        }
        runCatching { ctx.torTransport.stop() }.onFailure { error ->
            AppLog.error(
                component = LogComponent.ROUTER,
                event = LogEvent.SESSION_FAILED,
                message = "Tor transport stop failed",
                throwable = error,
            )
        }

        listOfNotNull(
            torIncomingJob,
            webRtcIncomingEnvelopeJob,
            webRtcSignalerJob,
            torLinkKeeperJob,
            webRtcLinkKeeperJob,
            outboxRetryJob,
            outboxOutcomeJob,
            dispositions,
        ).plus(serviceJobs).plus(presenceJobs).forEach { it.cancelAndJoin() }

        torIncomingJob = null
        webRtcIncomingEnvelopeJob = null
        webRtcSignalerJob = null
        torLinkKeeperJob = null
        webRtcLinkKeeperJob = null
        outboxRetryJob = null
        outboxOutcomeJob = null
        serviceJobs = emptyList()
        presenceJobs = emptyList()
        scope.cancel()

        AppLog.info(
            component = LogComponent.ROUTER,
            event = LogEvent.STOPPED,
            message = "Router stopped",
            fields = mapOf("torEndpoint" to lastEndpoint.toString()),
        )
        started = false
    }

    /**
     * First on a stop, while links, their keepers and inbound ACKs still work: gets what this device alone holds to
     * relays, and the phones it owes a wake woken. The orchestrator has stopped, so it sends nothing more.
     */
    private suspend fun handOverUnconfirmedMessages() {
        val finished = try {
            withTimeoutOrNull(ctx.routerConfig.value.closingHandOverBudget) {
                outboxProcessor.handOverToRelays()
                pushWakes.handOverToProviders()
            } != null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.warn(
                component = LogComponent.ROUTER,
                event = LogEvent.OUTBOX_PROCESS_FAILED,
                message = "Handing messages over to relays failed; stopping anyway",
                fields = mapOf("error" to e.toString()),
            )
            return
        }
        if (!finished) {
            AppLog.info(
                component = LogComponent.ROUTER,
                event = LogEvent.OUTBOX_PROCESSED,
                message = "Stopping with messages no relay has confirmed or wakes nobody has answered; they go at the next start",
            )
        }
    }

    override fun isRunning(): Boolean = lifecycle.isRunning

    /**
     * Each tagged outcome goes to the service that declares its kind — a mailbox hand-off, never a
     * blocking switch: the services consume in their own loops.
     */
    private fun routeOutcome(outcome: OutboxOutcome) {
        val service = outcomeServices[outcome.tag.kind]
            ?: error("No router service owns ${outcome.tag.kind} outcomes")
        service.offerOutcome(outcome)
    }
}
