package org.yapyap.wiring

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.io.files.Path
import org.yapyap.crypto.e2ee.CryptoPeerLocks
import org.yapyap.crypto.e2ee.maintenance.CryptoMaintenance
import org.yapyap.crypto.e2ee.manager.DefaultCryptoSessionManager
import org.yapyap.crypto.e2ee.session.X3dhHandshake
import org.yapyap.crypto.identity.DefaultSignedPreKeyRotation
import org.yapyap.crypto.signature.DefaultSignatureProvider
import org.yapyap.crypto.store.DefaultCryptoSessionStore
import org.yapyap.crypto.store.DefaultOneTimePreKeyStore
import org.yapyap.crypto.store.DefaultPeerOneTimePreKeyStore
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.media.DefaultMedia
import org.yapyap.media.MediaConfig
import org.yapyap.orchestrator.BootPhase
import org.yapyap.orchestrator.BootProgress
import org.yapyap.orchestrator.LocalIdentityWatch
import org.yapyap.orchestrator.NodeMode
import org.yapyap.orchestrator.OnboardingState
import org.yapyap.orchestrator.TransportStatusMonitor
import org.yapyap.orchestrator.boot.BootConfig
import org.yapyap.orchestrator.boot.Node
import org.yapyap.orchestrator.boot.ResetRequest
import org.yapyap.orchestrator.dag.DefaultDagEngine
import org.yapyap.orchestrator.dag.DefaultDerivedRooms
import org.yapyap.orchestrator.file.DefaultFileDescriptorStore
import org.yapyap.orchestrator.file.DefaultFilePlaintextSource
import org.yapyap.orchestrator.file.DefaultFilePullCoordinator
import org.yapyap.orchestrator.file.DefaultFileReceiveStore
import org.yapyap.orchestrator.file.DefaultFileRequestSource
import org.yapyap.orchestrator.file.DefaultFileStore
import org.yapyap.orchestrator.file.DefaultOutgoingAttachments
import org.yapyap.orchestrator.file.DefaultPendingFilePullStore
import org.yapyap.orchestrator.file.MediaPush
import org.yapyap.orchestrator.file.NoFileRequests
import org.yapyap.orchestrator.file.receive.ReceiveEngine
import org.yapyap.orchestrator.file.receive.ReceivePaths
import org.yapyap.orchestrator.fold.global.DefaultGlobalEventProjector
import org.yapyap.orchestrator.fold.global.IdentityStateChange
import org.yapyap.orchestrator.fold.room.DefaultRoomEventProjector
import org.yapyap.orchestrator.fold.room.RoomStateChange
import org.yapyap.orchestrator.maintenance.MaintenanceScheduler
import org.yapyap.orchestrator.onboarding.DefaultOnboardingProvider
import org.yapyap.orchestrator.onboarding.DefaultRecoveryResponder
import org.yapyap.orchestrator.onboarding.LocalSetup
import org.yapyap.orchestrator.pipeline.DefaultInboundMessagePipeline
import org.yapyap.orchestrator.push.PushGatewayKeyCheck
import org.yapyap.orchestrator.read.DefaultReadTipStore
import org.yapyap.orchestrator.read.ReadPositions
import org.yapyap.orchestrator.read.ReadTracker
import org.yapyap.orchestrator.read.UnreadWalk
import org.yapyap.orchestrator.runtime.DefaultOrchestratorRuntime
import org.yapyap.orchestrator.runtime.call.LocalCallState
import org.yapyap.orchestrator.runtime.identity.DeviceServicesPublisher
import org.yapyap.orchestrator.runtime.identity.SignedPreKeyPublisher
import org.yapyap.orchestrator.space.DefaultSpaceOfferInbox
import org.yapyap.orchestrator.store.DefaultAccountSettingsStore
import org.yapyap.orchestrator.store.DefaultCausalHoldRepository
import org.yapyap.orchestrator.store.DefaultMessageDeliveryRepository
import org.yapyap.orchestrator.store.DefaultMessageRepository
import org.yapyap.orchestrator.store.DefaultMetadataRepository
import org.yapyap.orchestrator.store.DefaultNetworkGenesisStore
import org.yapyap.orchestrator.store.DefaultPendingSyncRepository
import org.yapyap.orchestrator.store.DefaultRoomFoldStore
import org.yapyap.orchestrator.store.DefaultRoomRepository
import org.yapyap.orchestrator.store.DefaultSpaceRepository
import org.yapyap.orchestrator.store.MessageReprojector
import org.yapyap.orchestrator.sync.DefaultFrontierSnapshotProvider
import org.yapyap.orchestrator.sync.DefaultRoomVisibility
import org.yapyap.orchestrator.sync.DefaultSyncCoordinator
import org.yapyap.orchestrator.sync.DefaultSyncPayloadProvider
import org.yapyap.protection.envelope.BootstrapProtection
import org.yapyap.protection.envelope.RatchetFileProtection
import org.yapyap.protection.envelope.RatchetMessageProtection
import org.yapyap.protection.envelope.RatchetSealer
import org.yapyap.protection.envelope.RatchetWebRtcSignalProtection
import org.yapyap.protection.envelope.SignedHopProtection
import org.yapyap.protection.service.EnvelopeProtections
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.DeviceService
import org.yapyap.routing.link.TorPeerSessions
import org.yapyap.routing.router.DefaultRouter
import org.yapyap.routing.router.DirectLinkStatus
import org.yapyap.routing.router.LocalTransportStatus
import org.yapyap.routing.router.RelayStatus
import org.yapyap.routing.router.RoutingContext
import org.yapyap.routing.store.DefaultDeviceRouteStore
import org.yapyap.routing.store.DefaultFileIncomingStore
import org.yapyap.routing.store.DefaultFilePullAttemptStore
import org.yapyap.routing.store.DefaultFileSealStore
import org.yapyap.routing.store.DefaultFileTransferStore
import org.yapyap.routing.store.DefaultPacketDeduplicator
import org.yapyap.routing.store.DefaultPacketOutbox
import org.yapyap.routing.store.DefaultSyncAttemptStore
import org.yapyap.routing.store.PacketStoreMaintenance
import org.yapyap.transport.push.DefaultFcmClient
import org.yapyap.transport.push.DefaultWebPushClient
import org.yapyap.transport.push.pushHttpClient
import org.yapyap.transport.push.webPushHttpClient
import org.yapyap.transport.tor.backend.TorHealth
import org.yapyap.transport.tor.transport.DefaultTorTransport
import org.yapyap.transport.webrtc.backend.WebRtcIceServerConfig
import org.yapyap.transport.webrtc.port.IceServerSource
import org.yapyap.transport.webrtc.transport.WebRtcTransport
import kotlin.time.Clock

/** Where a node keeps its files inside the data directory. */
internal class DataLayout(val dataDirectory: Path) {
    val databaseFile = Path(dataDirectory, "vault.db")
    val torStateRoot = Path(dataDirectory, "tor")
    val logDirectory = Path(dataDirectory, "logs")
    val userSettingsFile = Path(dataDirectory, "userSettings.toml")
    val servicesFile = Path(dataDirectory, "services.toml")
    val stateFile = Path(dataDirectory, "state.toml")
    val filesDirectory = Path(dataDirectory, "files")
    val fileStoreDirectory = Path(filesDirectory, "store")
    val fileIncomingDirectory = Path(filesDirectory, "incoming")
}

/**
 * Phase two of a node: every component that needs the local identity, built on a [VaultGraph].
 * Construction only wires; [start] starts components in dependency order. Built fresh per start.
 */
internal class NodeGraph(
    vault: VaultGraph,
    private val bootConfig: BootConfig,
    platform: Platform,
    loopback: LoopbackTransport,
    layout: DataLayout,
    localDeviceId: PeerId,
    private val scope: CoroutineScope,
) : Node {
    private val config = vault.configStore
    private val database = vault.database
    private val crypto = vault.cryptoProvider
    private val localIdentity = vault.localIdentity
    private val localKeys = vault.localKeys
    private val peerKeys = vault.peerKeys

    // The whole identity store stays here; each component gets the narrow view it needs.
    private val identityStore = vault.identityStore
    private val clock = Clock.System

    // The node's media stack: it owns the WebRTC engine the transport borrows, and lives until stop(). A relay has no
    // direct path and builds none (docs/modules/headless/plan.md §4).
    private val mediaConfig = MediaConfig()
    private val media = if (bootConfig.mode == NodeMode.HEADLESS_RELAY) {
        null
    } else {
        DefaultMedia(platform.mediaNative(mediaConfig), scope, config = mediaConfig)
    }

    // Transports
    private val torBackend = vault.torBackend
    private val torTransport = DefaultTorTransport(torBackend, config.torConfig)

    private val webRtcTransport: WebRtcTransport =
        webRtcTransport(
            loopback,
            media,
            platform.networkMonitor,
            IceServerSource {
                identityStore.getActiveDeviceServices().values.flatten()
                    .filterIsInstance<DeviceService.IceServer>()
                    .filter { it.usable }
                    .map { WebRtcIceServerConfig(it.urls, it.username, it.credential) }
            },
            config.webRtcConfig,
        )

    // Stores
    private val packetDeduplicator = DefaultPacketDeduplicator(database)
    private val packetOutbox = DefaultPacketOutbox(database)
    private val cryptoSessionStore = DefaultCryptoSessionStore(database)
    private val messageRepository = DefaultMessageRepository(database)
    private val deliveryRepository = DefaultMessageDeliveryRepository(database)
    private val causalHoldRepository = DefaultCausalHoldRepository(database)
    private val roomRepository = DefaultRoomRepository(database)
    private val spaceRepository = DefaultSpaceRepository(database)
    private val pendingSyncRepository = DefaultPendingSyncRepository(database)
    private val deviceRoutes = DefaultDeviceRouteStore(database, identityStore, config.routerConfig)
    private val fileSealStore = DefaultFileSealStore(database)
    private val fileTransferStore = DefaultFileTransferStore(database)
    private val fileIncomingStore = DefaultFileIncomingStore(database)
    private val filePullAttemptStore = DefaultFilePullAttemptStore(database)
    private val fileDescriptorStore = DefaultFileDescriptorStore(database)
    private val fileReceiveStore = DefaultFileReceiveStore(database)
    private val metadataRepository = DefaultMetadataRepository(database)
    private val fileAccess = platform.fileAccess()
    private val fileStore = DefaultFileStore(
        descriptors = fileDescriptorStore,
        crypto = crypto,
        files = fileAccess,
        storeDirectory = layout.fileStoreDirectory,
        clock = clock,
    )

    // File machinery the router runs against: the receive engine (ingest port, ended receives)
    // and the request source (coverage, candidates, serve gate). Neither needs the router.
    private val roomVisibility = DefaultRoomVisibility(
        messages = messageRepository,
        rooms = roomRepository,
    )

    // Which room ids are DMs, and whose (docs/modules/friends/friends.md §3.2).
    private val derivedRooms = DefaultDerivedRooms(identityStore, localIdentity, crypto)
    private val receivePaths = ReceivePaths(incomingDir = layout.fileIncomingDirectory)
    private val pendingFilePullStore = DefaultPendingFilePullStore(database)
    private val fileReceiveEngine = ReceiveEngine(
        receives = fileReceiveStore,
        descriptors = fileDescriptorStore,
        pullRows = pendingFilePullStore,
        crypto = crypto,
        files = fileAccess,
        paths = receivePaths,
        config = config.orchestratorConfig,
        fileStore = fileStore,
        clock = clock,
    )
    private val fileRequestSource = if (bootConfig.mode == NodeMode.HEADLESS_RELAY) {
        NoFileRequests()
    } else {
        DefaultFileRequestSource(
            messages = messageRepository,
            visibility = roomVisibility,
            receives = fileReceiveStore,
            descriptors = fileDescriptorStore,
            localIdentity = localIdentity,
            coverage = fileReceiveEngine,
            media = metadataRepository,
            rooms = roomRepository,
        )
    }

    // Crypto and envelope protection
    private val cryptoPeerLocks = CryptoPeerLocks()
    private val oneTimePreKeys = DefaultOneTimePreKeyStore(database, vault.keyStore, crypto)
    private val peerOneTimePreKeys = DefaultPeerOneTimePreKeyStore(database)
    private val cryptoSessionManager = DefaultCryptoSessionManager(
        crypto = crypto,
        x3dh = X3dhHandshake(crypto),
        sessionStore = cryptoSessionStore,
        localIdentity = localIdentity,
        localKeys = localKeys,
        peerKeys = peerKeys,
        oneTimePreKeys = oneTimePreKeys,
        peerOneTimePreKeys = peerOneTimePreKeys,
        cryptoLimits = MessageLimits.FIXED.crypto,
        sessionConfig = config.cryptoConfig,
        peerLocks = cryptoPeerLocks,
    )
    private val signatureProvider = DefaultSignatureProvider(localKeys, peerKeys, crypto)
    private val ratchet = RatchetSealer(cryptoSessionManager)
    private val envelopeProtections = EnvelopeProtections(
        hop = SignedHopProtection(signatureProvider, crypto),
        signal = RatchetWebRtcSignalProtection(ratchet),
        message = RatchetMessageProtection(ratchet),
        bootstrap = BootstrapProtection(crypto, vault.bootstrapSessionStore),
        file = RatchetFileProtection(ratchet, crypto),
    )

    // Push senders (docs/modules/mobile/push-notifications.md §2), closed on stop. Endpoints are URLs members supply, so
    // they get a client of their own, which connects to public addresses only.
    private val pushHttp = pushHttpClient()
    private val webPushHttp = webPushHttpClient()
    private val fcm = DefaultFcmClient(pushHttp, clock)
    private val pushGatewayKeys = DefaultPushGatewayKeys(fcm)
    private val webPush = DefaultWebPushClient(webPushHttp)
    private val alertEndpoints = DefaultAlertEndpoints(webPush)

    // What this device hosts for the network (docs/modules/headless/plan.md §9.2).
    private val hostedServices =
        DefaultHostedServicesStore(layout.servicesFile, platform.configFileWatcher(layout.servicesFile))
    private val pushGatewayKeyCheck = PushGatewayKeyCheck(hostedServices, pushGatewayKeys)

    // Router, with the orchestrator-side content it advertises and serves
    // The router's ambient world: wiring supplies the facts routing does not build (identity,
    // the device directory, transports, live links, sealing, time and rules), and the router
    // assembles its own kernel and services.
    private val torPeers = TorPeerSessions(deviceRoutes, torTransport)
    private val routingContext = RoutingContext(
        localIdentity = localIdentity,
        localDeviceId = localDeviceId,
        devices = identityStore,
        torTransport = torTransport,
        webRtcTransport = webRtcTransport,
        torPeers = torPeers,
        transportLimits = TRANSPORT_LIMITS,
        fileLimits = FILE_LIMITS,
        envelopeProtections = envelopeProtections,
        clock = clock,
        routerConfig = config.routerConfig,
    )

    private val localCallState = LocalCallState(roomRepository, clock, config.orchestratorConfig)

    // Built before the router, which stores offers through it; only a full client takes offers (the runtime starts it).
    private val spaceOfferInbox = DefaultSpaceOfferInbox(
        spaceRepository = spaceRepository,
        roomRepository = roomRepository,
        identity = identityStore,
        localIdentity = localIdentity,
        config = config.orchestratorConfig,
        clock = clock,
    )

    // Built before the router too, which stores the read state of the account's other devices through them.
    private val unreadWalk = UnreadWalk(messageRepository, config.orchestratorConfig)
    private val readPositions = ReadPositions(DefaultReadTipStore(database))

    private val router = DefaultRouter(
        ctx = routingContext,
        routes = deviceRoutes,
        packetDeduplicator = packetDeduplicator,
        packetOutbox = packetOutbox,
        peerAvailabilityStore = deviceRoutes,
        syncAttemptStore = DefaultSyncAttemptStore(database),
        syncPayloadProvider = DefaultSyncPayloadProvider(
            messageRepository = messageRepository,
            pendingSyncRepository = pendingSyncRepository,
            orchestratorConfig = config.orchestratorConfig,
            visibility = roomVisibility,
        ),
        frontierSnapshotProvider = DefaultFrontierSnapshotProvider(
            roomRepository,
            messageRepository,
            roomVisibility,
            localDeviceId,
        ),
        spaceOffers = spaceOfferInbox.takeIf { bootConfig.mode == NodeMode.FULL_CLIENT },
        readStates = readPositions.takeIf { bootConfig.mode == NodeMode.FULL_CLIENT },
        callPresenceSnapshotProvider = localCallState,
        fileIngest = fileReceiveEngine,
        fileRequests = fileRequestSource,
        filePlaintext = DefaultFilePlaintextSource(fileDescriptorStore, fileStore, fileAccess, crypto),
        fileSealStore = fileSealStore,
        fileTransferStore = fileTransferStore,
        fileIncomingStore = fileIncomingStore,
        filePullAttemptStore = filePullAttemptStore,
        fcm = fcm,
        webPush = webPush,
        pushGatewayCredentials = HostedPushGatewayCredentials(hostedServices),
    )

    // History, folds and sync
    // Rewrites the projection of stored messages written by older projection code (docs/modules/message-storage.md §4).
    private val messageReprojector = MessageReprojector(messageRepository)

    private val dagEngine = DefaultDagEngine(
        messageRepository = messageRepository,
        causalHoldRepository = causalHoldRepository,
        roomRepository = roomRepository,
        derivedRooms = derivedRooms,
        identityReader = identityStore,
        localIdentity = localIdentity,
        signatureProvider = signatureProvider,
        cryptoProvider = crypto,
        clock = clock,
    )
    private val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)

    // Global control plane: sole writer of chain-derived identity columns. Owns the GLOBAL
    // room fold (boot + every ingest trigger) and the publish path used by the sponsor
    // service, the recovery responder, and setup.
    // Outgoing attachments: import + classification + pushes (message attachments and profile media), owned by the file service.
    private val outgoingAttachments = DefaultOutgoingAttachments(
        fileStore = fileStore,
        descriptors = fileDescriptorStore,
        access = fileAccess,
        fileCarrier = router.files,
        config = config.orchestratorConfig,
    )

    private val mediaPush = MediaPush(outgoingAttachments, roomRepository, localIdentity)
    private val globalEventProjector = DefaultGlobalEventProjector(
        dagEngine = dagEngine,
        pipeline = pipeline,
        messageRepository = messageRepository,
        identityReader = identityStore,
        identityWriter = identityStore,
        localIdentity = localIdentity,
        roomRepository = roomRepository,
        messageCarrier = router.messages,
        cryptoProvider = crypto,
        metadata = metadataRepository,
        config = config.orchestratorConfig,
        mediaPush = mediaPush,
        genesisStore = DefaultNetworkGenesisStore(database),
        peerKeyDirectory = identityStore,
    )

    private val torAccess = object : TorAccess {
        override val online = torBackend.health.map { it == TorHealth.Ready }
        override suspend fun socksPort(): Int? = torBackend.socksPort()
    }

    // The network's policy file, fetched through this node's Tor (docs/modules/updates.md §2.3).
    private val networkPolicyLoader = NetworkPolicyLoader(
        config = config.networkPolicyConfig,
        chain = globalEventProjector.networkPolicySource,
        sink = config,
        tor = torAccess,
        fetcher = torFetcher(),
        clock = clock,
    )

    // New releases (docs/modules/updates.md §4.1), for the runtime to show: a relay is updated by its package's timer.
    private val releaseFeedLoader = ReleaseFeedLoader(
        config = config.releaseFeedConfig,
        runningVersion = BuildInfo.VERSION,
        platform = if (BuildInfo.updateCheck && bootConfig.mode == NodeMode.FULL_CLIENT) platform.releasePlatform else null,
        tor = torAccess,
        fetcher = torFetcher(),
    )

    // Maintenance (after the projector: signed-prekey rotation publishes through it)
    private val signedPreKeyRotation = DefaultSignedPreKeyRotation(
        store = identityStore,
        provisioning = vault.identityProvisioning,
        keyStore = vault.keyStore,
        config = config.cryptoConfig,
    )
    private val maintenance = MaintenanceScheduler(
        tasks = listOf(
            PacketStoreMaintenance(packetOutbox, packetDeduplicator, config.routerConfig)::run,
            CryptoMaintenance(
                sessionStore = cryptoSessionStore,
                peerDirectory = identityStore,
                signedPreKeyRotation = signedPreKeyRotation,
                oneTimePreKeys = oneTimePreKeys,
                peerOneTimePreKeys = peerOneTimePreKeys,
                sessionConfig = config.cryptoConfig,
                peerLocks = cryptoPeerLocks,
            )::run,
            SignedPreKeyPublisher(signedPreKeyRotation, globalEventProjector, identityStore)::run,
        ),
        config = config.orchestratorConfig,
    )

    private val deviceServicesPublisher = DeviceServicesPublisher(
        store = hostedServices,
        projector = globalEventProjector,
        identityReader = identityStore,
    )

    // Room plane: sole writer of chain-derived room state (membership, access, space catalogs).
    private val accountSettingsStore = DefaultAccountSettingsStore(database)

    private val roomFoldStore = DefaultRoomFoldStore(
        database = database,
        rooms = roomRepository,
        spaces = spaceRepository,
        metadata = metadataRepository,
        messages = messageRepository,
        accountSettings = accountSettingsStore,
    )

    private val roomEventProjector = DefaultRoomEventProjector(
        pipeline = pipeline,
        dagEngine = dagEngine,
        globalEventProjector = globalEventProjector,
        messageRepository = messageRepository,
        roomRepository = roomRepository,
        foldStore = roomFoldStore,
        identityReader = identityStore,
        localIdentity = localIdentity,
        cryptoProvider = crypto,
        messageCarrier = router.messages,
        mediaPush = mediaPush,
        config = config.orchestratorConfig,
        derivedRooms = derivedRooms,
    )

    private val syncCoordinator = DefaultSyncCoordinator(
        pipeline = pipeline,
        roomRepository = roomRepository,
        messageRepository = messageRepository,
        pendingSyncRepository = pendingSyncRepository,
        messageCarrier = router.messages,
        roomChanges = roomEventProjector.stateChanges,
        publishedJoins = roomEventProjector.publishedJoins,
        identityChanges = globalEventProjector.stateChanges,
        orchestratorConfig = config.orchestratorConfig,
    )

    // File pull trigger: when to ask for a file, through the router's file carrier.
    private val filePullCoordinator = DefaultFilePullCoordinator(
        pending = pendingFilePullStore,
        receives = fileReceiveStore,
        descriptors = fileDescriptorStore,
        control = fileReceiveEngine,
        fileStore = fileStore,
        fileCarrier = router.files,
        pipeline = pipeline,
        receiveEvents = fileReceiveEngine.receiveEvents,
        config = config.orchestratorConfig,
        media = metadataRepository,
        rooms = roomRepository,
        localIdentity = localIdentity,
        mediaChanges = merge(
            globalEventProjector.stateChanges
                .filterIsInstance<IdentityStateChange.AccountMetadataChanged>()
                .map { },
            roomEventProjector.stateChanges
                .filterIsInstance<RoomStateChange.SpaceChanged>()
                .map { },
        ),
        mediaMaxBytes = config.smallFileMaxBytes,
        clock = clock,
    )

    // Onboarding. Newcomer onboarding runs in every mode: headless relays have no runtime yet must
    // still be onboarded as newcomers. The recovery responder serves OTHER nodes' account-recovery
    // requests, also in every mode — an always-on relay is exactly the bootstrap endpoint a
    // recovering device points at.
    private val onboardingProvider = DefaultOnboardingProvider(
        bootstrapCarrier = router.bootstrap,
        sessionStore = vault.bootstrapSessionStore,
        syncCoordinator = syncCoordinator,
        identityReader = identityStore,
        provisionalSeeder = identityStore,
        projector = globalEventProjector,
        clock = clock,
        config = config.orchestratorConfig,
    )
    private val recoveryResponder = DefaultRecoveryResponder(
        bootstrapCarrier = router.bootstrap,
        presence = router.presence,
        identityReader = identityStore,
        messageRepository = messageRepository,
        localDeviceType = bootConfig.localDeviceType,
        projector = globalEventProjector,
    )

    private val transportStatusMonitor = TransportStatusMonitor(router.presence)
    private val identityWatch = LocalIdentityWatch(
        identityChanges = globalEventProjector.stateChanges,
        onboardingState = onboardingProvider.state,
        identityReader = identityStore,
    )

    override val setup = LocalSetup(
        localIdentity = localIdentity,
        localKeys = localKeys,
        cryptoProvider = crypto,
        onboardingProvider = onboardingProvider,
        globalEventProjector = globalEventProjector,
        presence = router.presence,
        bootstrapCarrier = router.bootstrap,
        localDeviceType = bootConfig.localDeviceType,
    )

    override val runtime: DefaultOrchestratorRuntime? =
        if (bootConfig.mode != NodeMode.FULL_CLIENT || media == null) null else DefaultOrchestratorRuntime(
            dagEngine = dagEngine,
            messageCarrier = router.messages,
            bootstrapCarrier = router.bootstrap,
            presence = router.presence,
            callCarrier = router.calls,
            media = media,
            callMedia = media,
            localCallState = localCallState,
            clock = clock,
            pipeline = pipeline,
            messageRepository = messageRepository,
            deliveryRepository = deliveryRepository,
            causalHoldRepository = causalHoldRepository,
            localIdentity = localIdentity,
            maxTextMessageBytes = MessageLimits.FIXED.maxTextMessageBytes,
            maxContentBytes = MessageLimits.FIXED.maxContentBytes,
            orchestratorConfig = config.orchestratorConfig,
            userSettings = config,
            networkPolicy = networkPolicyLoader.status,
            version = BuildInfo.VERSION,
            updates = releaseFeedLoader.update,
            checkUpdates = releaseFeedLoader::checkNow,
            onboardingProvider = onboardingProvider,
            identityReader = identityStore,
            identityProvisioning = vault.identityProvisioning,
            cryptoProvider = crypto,
            globalEventProjector = globalEventProjector,
            roomEventProjector = roomEventProjector,
            derivedRooms = derivedRooms,
            roomRepository = roomRepository,
            accountSettingsReader = accountSettingsStore,
            spaceRepository = spaceRepository,
            spaceOfferInbox = spaceOfferInbox,
            localDeviceType = bootConfig.localDeviceType,
            outgoingAttachments = outgoingAttachments,
            fileReceives = fileReceiveStore,
            fileDescriptors = fileDescriptorStore,
            filePulls = pendingFilePullStore,
            fileChanges = listOf(fileDescriptorStore, fileReceiveStore, pendingFilePullStore),
            fileControl = filePullCoordinator,
            fileAccess = fileAccess,
            metadata = metadataRepository,
            smallFileMaxBytes = config.smallFileMaxBytes,
            hostedServices = hostedServices,
            pushGatewayKeys = pushGatewayKeys,
            alertEndpoints = alertEndpoints,
            pushWakes = router.push,
            ownDevices = router.ownDevices,
            readTracker = ReadTracker(
                positions = readPositions,
                walk = unreadWalk,
                messages = messageRepository,
                rooms = roomRepository,
                pendingSyncs = pendingSyncRepository,
                pipeline = pipeline,
                dagEngine = dagEngine,
                roomEvents = roomEventProjector,
                globalEvents = globalEventProjector,
                syncCoordinator = syncCoordinator,
                messageCarrier = router.messages,
                localIdentity = localIdentity,
                config = config.orchestratorConfig,
            ),
        )

    override val onboardingState: StateFlow<OnboardingState> get() = onboardingProvider.state
    override val transportStatus: StateFlow<LocalTransportStatus> get() = transportStatusMonitor.status
    override val directLinkStatus: StateFlow<DirectLinkStatus> get() = transportStatusMonitor.directLink
    override val resetRequests: Flow<ResetRequest> get() = identityWatch.resetRequests

    override suspend fun start(onProgress: (BootProgress) -> Unit) {
        onProgress(BootProgress(BootPhase.ROUTER, 0, 0))
        maintenance.start(scope)
        // Background scan of the stored history; every row ingest writes from here on is already current,
        // so nothing it must catch up on depends on the router, the pipeline or the DAG engine.
        messageReprojector.start(scope)
        // The receive engine recovers before routing accepts FILE envelopes: ingest defers until done.
        fileReceiveEngine.start(scope)
        outgoingAttachments.start(scope)
        router.start()
        networkPolicyLoader.start(scope)
        releaseFeedLoader.start(scope)
        AppLog.info(
            component = LogComponent.ORCHESTRATOR,
            event = LogEvent.STARTED,
            message = "Router started",
        )
        pipeline.start(scope)
        syncCoordinator.start(scope)
        // A relay fetches no files: nobody looks at them there.
        if (bootConfig.mode == NodeMode.FULL_CLIENT) filePullCoordinator.start(scope)
        globalEventProjector.start(scope)
        hostedServices.start(scope)
        deviceServicesPublisher.start(scope)
        pushGatewayKeyCheck.start(scope)
        // Started after the global projector so the room boot sweep sees committed identity;
        // deferred rows land on the next GLOBAL commit anyway.
        onProgress(BootProgress(BootPhase.FOLDS, 0, 0))
        roomEventProjector.start(scope) { done, total ->
            onProgress(BootProgress(BootPhase.FOLDS, done, total))
        }
        onboardingProvider.start(scope)
        transportStatusMonitor.start(scope)
        recoveryResponder.start(scope)
        runtime?.start(scope)
        onProgress(BootProgress(BootPhase.READY, 0, 0))
    }

    override suspend fun announceOnline() = router.presence.announceOnline()

    override suspend fun relayStatus(): RelayStatus = router.messages.relayStatus()

    override suspend fun stop() {
        try {
            runtime?.stop()
            filePullCoordinator.stop()
            router.stop()
            // After the router, which hands it what still arrives.
            fileReceiveEngine.stop()
        } finally {
            // After the router: the transports it stopped borrowed the engine and the local tracks. Also when a stop
            // before it failed, so the native stack is not left behind.
            media?.stop()
            // After the router too, which has ended every push under way.
            pushHttp.close()
            webPushHttp.close()
        }
    }
}
