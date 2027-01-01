package org.yapyap.orchestrator.runtime

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import org.yapyap.config.AvailableUpdate
import org.yapyap.config.UpdateCheck
import org.yapyap.config.NetworkPolicyStatus
import org.yapyap.crypto.identity.IdentityProvisioning
import org.yapyap.crypto.identity.LocalIdentity
import org.yapyap.crypto.primitives.CryptoProvider
import org.yapyap.media.CallMedia
import org.yapyap.media.Media
import org.yapyap.orchestrator.DeviceUse
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.orchestrator.status.OwnStatus
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.dag.DagEngine
import org.yapyap.orchestrator.dag.DerivedRooms
import org.yapyap.orchestrator.file.FileChanges
import org.yapyap.orchestrator.file.FileDescriptorReader
import org.yapyap.orchestrator.file.FileReceiveReader
import org.yapyap.orchestrator.file.FileUserControl
import org.yapyap.orchestrator.file.OutgoingAttachments
import org.yapyap.orchestrator.file.PendingFilePullReader
import org.yapyap.orchestrator.file.ProfileImageImporter
import org.yapyap.orchestrator.file.io.FileAccess
import org.yapyap.orchestrator.fold.global.GlobalEventProjector
import org.yapyap.orchestrator.fold.room.RoomEventProjector
import org.yapyap.orchestrator.hosting.HostedServicesStore
import org.yapyap.orchestrator.identity.IdentityReader
import org.yapyap.orchestrator.onboarding.OnboardingProvider
import org.yapyap.orchestrator.pipeline.InboundMessagePipeline
import org.yapyap.orchestrator.push.AlertEndpoints
import org.yapyap.orchestrator.push.PhoneHandover
import org.yapyap.orchestrator.push.PushGatewayKeys
import org.yapyap.orchestrator.read.ReadTracker
import org.yapyap.orchestrator.runtime.account.AccountService
import org.yapyap.orchestrator.runtime.account.DefaultAccountService
import org.yapyap.orchestrator.runtime.admin.AdminService
import org.yapyap.orchestrator.runtime.admin.DefaultAdminService
import org.yapyap.orchestrator.runtime.call.CallLogWriter
import org.yapyap.orchestrator.runtime.call.CallService
import org.yapyap.orchestrator.runtime.call.DefaultCallService
import org.yapyap.orchestrator.runtime.call.LocalCallState
import org.yapyap.orchestrator.runtime.config.ConfigService
import org.yapyap.orchestrator.runtime.config.DefaultConfigService
import org.yapyap.orchestrator.runtime.config.UserSettings
import org.yapyap.orchestrator.runtime.file.DefaultFileTransferService
import org.yapyap.orchestrator.runtime.file.FileTransferService
import org.yapyap.orchestrator.runtime.friend.DefaultFriendService
import org.yapyap.orchestrator.runtime.friend.FriendService
import org.yapyap.orchestrator.runtime.hosting.DefaultHostingService
import org.yapyap.orchestrator.runtime.hosting.HostingService
import org.yapyap.orchestrator.runtime.identity.DefaultIdentityService
import org.yapyap.orchestrator.runtime.identity.IdentityService
import org.yapyap.orchestrator.runtime.message.DefaultMessagingService
import org.yapyap.orchestrator.runtime.message.MessagingService
import org.yapyap.orchestrator.runtime.onboarding.DefaultOnboardingService
import org.yapyap.orchestrator.runtime.onboarding.OnboardingService
import org.yapyap.orchestrator.runtime.push.DefaultPushService
import org.yapyap.orchestrator.runtime.push.PushService
import org.yapyap.orchestrator.runtime.room.DefaultRoomService
import org.yapyap.orchestrator.runtime.room.RoomService
import org.yapyap.orchestrator.runtime.settings.AccountSettingsService
import org.yapyap.orchestrator.runtime.settings.DefaultAccountSettingsService
import org.yapyap.orchestrator.runtime.space.DefaultSpaceService
import org.yapyap.orchestrator.runtime.space.SpaceService
import org.yapyap.orchestrator.space.DefaultSpaceReconciler
import org.yapyap.orchestrator.space.SpaceJoins
import org.yapyap.orchestrator.space.SpaceOfferInbox
import org.yapyap.orchestrator.space.SpaceViewReader
import org.yapyap.orchestrator.store.AccountSettingsReader
import org.yapyap.orchestrator.store.CausalHoldRepository
import org.yapyap.orchestrator.store.MessageDeliveryRepository
import org.yapyap.orchestrator.store.MessageRepository
import org.yapyap.orchestrator.store.MetadataReader
import org.yapyap.orchestrator.store.RoomRepository
import org.yapyap.orchestrator.store.SpaceRepository
import org.yapyap.orchestrator.sync.DefaultRoomHistoryPush
import org.yapyap.protocol.DeviceType
import org.yapyap.routing.router.BootstrapCarrier
import org.yapyap.routing.router.CallCarrier
import org.yapyap.routing.router.MessageCarrier
import org.yapyap.routing.router.NodeActivity
import org.yapyap.routing.router.OwnDevices
import org.yapyap.routing.router.Presence
import org.yapyap.routing.router.Push
import kotlin.time.Clock

public interface OrchestratorRuntime {
    public val messaging: MessagingService
    public val config: ConfigService

    /** Bootstrap / onboarding handshake (scaffolding; bodies land with sprint 4). */
    public val onboarding: OnboardingService

    /** Read-only roster: accounts, devices, per-account presence. */
    public val identity: IdentityService

    /** Chat list, headers, and room creation. */
    public val rooms: RoomService

    /** Files: what this device has of each file, the stored-files list, download/cancel/delete. */
    public val files: FileTransferService

    /** Admin-gated global-event mutations. */
    public val admin: AdminService

    /** Self-service: own devices and account. */
    public val account: AccountService

    /** Calls: who is in each room's call, the call this device is in, ringing, join and leave. */
    public val calls: CallService

    /** Spaces: their rooms, members and policy, invitations and offers. */
    public val spaces: SpaceService

    /** Friends, friend requests and blocks. */
    public val friends: FriendService

    /** The account's private settings, the same on all its devices. */
    public val accountSettings: AccountSettingsService

    /** Push wakes: the network's push gateways, where this device is woken, and what its own gateway forwarded. */
    public val push: PushService

    /** The services this device hosts for the network: a TURN server, a push gateway. */
    public val hosting: HostingService

    /** Media devices (and, with the media work, local sources and remote streams). */
    public val media: Media

    /** This build: a release (1.2.3), a beta (1.2.3-beta4), or a nightly, which adds -nightlyYYYYMMDD. */
    public val version: String

    /** The release newer than this build, once the feed names one; null while there is none or updates are the store's. */
    public val updates: StateFlow<AvailableUpdate?>

    /** Looks for a newer release now, besides the regular look; [updates] has it by the time this returns. */
    public suspend fun checkForUpdates(): UpdateCheck

    /** What the node is busy with, for a shell that stops it once it is idle. */
    public val activity: StateFlow<NodeActivity>

    /**
     * Says whether somebody uses this device; the app reports it once the node runs, and at every change. On a desktop
     * the user's going away hands unread messages over to their phones ([PushService.handOver]). What others are shown of the
     * user follows it too ([AccountView.availability]).
     */
    public fun reportDeviceUse(use: DeviceUse)
    // sync added in a later sprint
}

internal class DefaultOrchestratorRuntime(
    dagEngine: DagEngine,
    private val messageCarrier: MessageCarrier,
    bootstrapCarrier: BootstrapCarrier,
    presence: Presence,
    callCarrier: CallCarrier,
    override val media: Media,
    callMedia: CallMedia,
    localCallState: LocalCallState,
    clock: Clock,
    pipeline: InboundMessagePipeline,
    messageRepository: MessageRepository,
    deliveryRepository: MessageDeliveryRepository,
    causalHoldRepository: CausalHoldRepository,
    localIdentity: LocalIdentity,
    maxTextMessageBytes: Int,
    maxContentBytes: Int,
    private val orchestratorConfig: StateFlow<OrchestratorConfig>,
    userSettings: UserSettings,
    networkPolicy: StateFlow<NetworkPolicyStatus>,
    override val version: String,
    override val updates: StateFlow<AvailableUpdate?>,
    private val checkUpdates: suspend () -> UpdateCheck,
    onboardingProvider: OnboardingProvider,
    identityReader: IdentityReader,
    identityProvisioning: IdentityProvisioning,
    cryptoProvider: CryptoProvider,
    globalEventProjector: GlobalEventProjector,
    roomEventProjector: RoomEventProjector,
    derivedRooms: DerivedRooms,
    roomRepository: RoomRepository,
    accountSettingsReader: AccountSettingsReader,
    spaceRepository: SpaceRepository,
    private val spaceOfferInbox: SpaceOfferInbox,
    localDeviceType: DeviceType,
    outgoingAttachments: OutgoingAttachments,
    fileReceives: FileReceiveReader,
    fileDescriptors: FileDescriptorReader,
    filePulls: PendingFilePullReader,
    fileChanges: List<FileChanges>,
    fileControl: FileUserControl,
    fileAccess: FileAccess,
    metadata: MetadataReader,
    smallFileMaxBytes: StateFlow<Long>,
    hostedServices: HostedServicesStore,
    pushGatewayKeys: PushGatewayKeys,
    alertEndpoints: AlertEndpoints,
    pushWakes: Push,
    ownDevices: OwnDevices,
    readTracker: ReadTracker,
) : OrchestratorRuntime {

    override val activity: StateFlow<NodeActivity> = presence.activity

    override suspend fun checkForUpdates(): UpdateCheck = checkUpdates()

    /** What the app reported; null until it has. */
    private val deviceUse = MutableStateFlow<DeviceUse?>(null)

    override fun reportDeviceUse(use: DeviceUse) {
        deviceUse.value = use
    }

    private val spaceViews = SpaceViewReader(roomRepository, spaceRepository, cryptoProvider)

    private val spaceJoins = SpaceJoins(roomRepository, messageRepository)

    private val callLog = CallLogWriter(dagEngine, roomRepository, messageCarrier)

    override val calls = DefaultCallService(
        callCarrier = callCarrier,
        ownDevices = ownDevices,
        media = callMedia,
        log = callLog,
        localCallState = localCallState,
        roomRepository = roomRepository,
        roomChanges = roomEventProjector.stateChanges,
        localIdentity = localIdentity,
        config = orchestratorConfig,
        clock = clock,
        spaceViews = spaceViews,
        roomEvents = roomEventProjector,
    )

    override val messaging = DefaultMessagingService(
        dagEngine = dagEngine,
        messageCarrier = messageCarrier,
        pipeline = pipeline,
        roomRepository = roomRepository,
        messageRepository = messageRepository,
        deliveryRepository = deliveryRepository,
        causalHoldRepository = causalHoldRepository,
        localIdentity = localIdentity,
        maxTextMessageBytes = maxTextMessageBytes,
        maxContentBytes = maxContentBytes,
        orchestratorConfig = orchestratorConfig,
        outgoingAttachments = outgoingAttachments,
        localCallNodes = callLog.appended,
        roomEvents = roomEventProjector,
        readTracker = readTracker,
    )

    override val files = DefaultFileTransferService(
        descriptors = fileDescriptors,
        receives = fileReceives,
        pulls = filePulls,
        messages = messageRepository,
        files = fileAccess,
        control = fileControl,
        changes = fileChanges,
    )

    override val onboarding = DefaultOnboardingService(
        provider = onboardingProvider,
        bootstrapCarrier = bootstrapCarrier,
        presence = presence,
        localIdentity = localIdentity,
        identityReader = identityReader,
        messageRepository = messageRepository,
        cryptoProvider = cryptoProvider,
        localDeviceType = localDeviceType,
        projector = globalEventProjector,
    )

    override val config = DefaultConfigService(userSettings, networkPolicy)

    override val rooms = DefaultRoomService(
        projector = roomEventProjector,
        roomRepository = roomRepository,
        messageRepository = messageRepository,
        pipeline = pipeline,
        dagEngine = dagEngine,
        identityReader = identityReader,
        localIdentity = localIdentity,
        spaceViews = spaceViews,
        metadata = metadata,
        derivedRooms = derivedRooms,
        globalEvents = globalEventProjector,
    )

    override val accountSettings = DefaultAccountSettingsService(accountSettingsReader, roomEventProjector)

    private val ownStatus = OwnStatus(
        presence = presence,
        deviceUse = deviceUse,
        chosen = accountSettings.settings.map { it?.chosenStatus },
        inCall = calls.current.map { it != null },
        config = orchestratorConfig,
    )

    override val friends = DefaultFriendService(
        roomRepository = roomRepository,
        messageRepository = messageRepository,
        roomEvents = roomEventProjector,
        globalEvents = globalEventProjector,
        pipeline = pipeline,
        dagEngine = dagEngine,
        derivedRooms = derivedRooms,
        identityReader = identityReader,
        localIdentity = localIdentity,
    )

    // Started after the room projector, whose boot sweep (control rooms first) runs asynchronously: the boot pass may
    // see pre-sweep rows and then does nothing harmful, and the sweep's RoomCommitted emissions enqueue passes again.
    private val spaceReconciler = DefaultSpaceReconciler(
        roomEventProjector = roomEventProjector,
        roomRepository = roomRepository,
        spaceRepository = spaceRepository,
        offerInbox = spaceOfferInbox,
        messageRepository = messageRepository,
        joins = spaceJoins,
        localIdentity = localIdentity,
        views = spaceViews,
        orchestratorConfig = orchestratorConfig,
        roomChanges = roomEventProjector.stateChanges,
        clock = clock,
    )

    private val roomHistoryPush = DefaultRoomHistoryPush(
        roomChanges = roomEventProjector.stateChanges,
        roomRepository = roomRepository,
        messageRepository = messageRepository,
        messageCarrier = messageCarrier,
        localIdentity = localIdentity,
        config = orchestratorConfig,
    )

    private val imageImporter = ProfileImageImporter(outgoingAttachments, fileAccess, smallFileMaxBytes)

    override val spaces = DefaultSpaceService(
        projector = roomEventProjector,
        joins = spaceJoins,
        views = spaceViews,
        roomRepository = roomRepository,
        messageRepository = messageRepository,
        spaceRepository = spaceRepository,
        metadata = metadata,
        offerInbox = spaceOfferInbox,
        messageCarrier = messageCarrier,
        identityReader = identityReader,
        localIdentity = localIdentity,
        orchestratorConfig = orchestratorConfig,
        spaceReconciler = spaceReconciler,
        imageImporter = imageImporter,
    )

    // Stateless (no StateFlow of its own, nothing to collect): no start/stop.
    override val account = DefaultAccountService(
        projector = globalEventProjector,
        localIdentity = localIdentity,
        identityReader = identityReader,
        identityProvisioning = identityProvisioning,
        onboardingState = onboardingProvider.state,
        metadata = metadata,
        imageImporter = imageImporter,
        orchestratorConfig = orchestratorConfig,
    )

    // Stateful in one field (the live localIsAdmin flag off the projector's
    // stateChanges): needs start/stop like the room service.
    override val admin = DefaultAdminService(
        projector = globalEventProjector,
        localIdentity = localIdentity,
        identityReader = identityReader,
        onboardingState = onboardingProvider.state,
    )

    // Views off the committed services and targets (re-read on fold events) and the router's gateway stats.
    override val push = DefaultPushService(
        identityReader = identityReader,
        projector = globalEventProjector,
        localIdentity = localIdentity,
        onboardingState = onboardingProvider.state,
        push = pushWakes,
        alertEndpoints = alertEndpoints,
        ownDevices = ownDevices,
        phoneHandover = PhoneHandover(ownDevices, pushWakes, readTracker, orchestratorConfig, deviceUse, localDeviceType),
    )

    override val hosting = DefaultHostingService(hostedServices, pushGatewayKeys)

    // Read-only roster: rows + router presence + fold events.
    override val identity = DefaultIdentityService(
        identityReader = identityReader,
        presence = presence,
        projector = globalEventProjector,
        ownStatus = ownStatus.status,
        metadata = metadata,
    )

    fun start(scope: CoroutineScope) {
        messaging.start(scope)
        calls.start(scope)
        rooms.start(scope)
        admin.start(scope)
        identity.start(scope)
        spaceOfferInbox.start(scope)
        spaceReconciler.start(scope)
        roomHistoryPush.start(scope)
        spaces.start(scope)
        friends.start(scope)
        accountSettings.start(scope)
        ownStatus.start(scope)
        push.start(scope)
        hosting.start(scope)
    }

    suspend fun stop() {
        ownStatus.stop()
        calls.stop()
        push.stop()
        messaging.stop()
        rooms.stop()
        admin.stop()
        identity.stop()
        spaces.stop()
        spaceReconciler.stop()
        roomHistoryPush.stop()
        spaceOfferInbox.stop()
        friends.stop()
        accountSettings.stop()
    }
}
