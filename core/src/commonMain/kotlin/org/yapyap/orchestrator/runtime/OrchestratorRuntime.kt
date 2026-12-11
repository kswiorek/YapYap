package org.yapyap.orchestrator.runtime

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import org.yapyap.crypto.identity.IdentityProvisioning
import org.yapyap.crypto.identity.LocalIdentity
import org.yapyap.crypto.primitives.CryptoProvider
import org.yapyap.media.CallMedia
import org.yapyap.media.Media
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.dag.DagEngine
import org.yapyap.orchestrator.file.FileChanges
import org.yapyap.orchestrator.file.FileDescriptorReader
import org.yapyap.orchestrator.file.FileReceiveReader
import org.yapyap.orchestrator.file.FileUserControl
import org.yapyap.orchestrator.file.OutgoingAttachments
import org.yapyap.orchestrator.file.PendingFilePullReader
import org.yapyap.orchestrator.file.io.FileAccess
import org.yapyap.orchestrator.fold.global.GlobalEventProjector
import org.yapyap.orchestrator.fold.room.RoomEventProjector
import org.yapyap.orchestrator.identity.IdentityReader
import org.yapyap.orchestrator.onboarding.OnboardingProvider
import org.yapyap.orchestrator.pipeline.InboundMessagePipeline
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
import org.yapyap.orchestrator.runtime.identity.DefaultIdentityService
import org.yapyap.orchestrator.runtime.identity.IdentityService
import org.yapyap.orchestrator.runtime.message.DefaultMessagingService
import org.yapyap.orchestrator.runtime.message.MessagingService
import org.yapyap.orchestrator.runtime.onboarding.DefaultOnboardingService
import org.yapyap.orchestrator.runtime.onboarding.OnboardingService
import org.yapyap.orchestrator.runtime.room.DefaultRoomService
import org.yapyap.orchestrator.runtime.room.RoomService
import org.yapyap.orchestrator.store.CausalHoldRepository
import org.yapyap.orchestrator.store.MessageDeliveryRepository
import org.yapyap.orchestrator.store.MessageRepository
import org.yapyap.orchestrator.store.MetadataReader
import org.yapyap.orchestrator.store.RoomRepository
import org.yapyap.protocol.DeviceType
import org.yapyap.routing.router.BootstrapCarrier
import org.yapyap.routing.router.CallCarrier
import org.yapyap.routing.router.MessageCarrier
import org.yapyap.routing.router.Presence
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

    /** Media devices (and, with the media work, local sources and remote streams). */
    public val media: Media
    // sync added in a later sprint
}

internal class DefaultOrchestratorRuntime(
    dagEngine: DagEngine,
    messageCarrier: MessageCarrier,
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
    maxTextMessageBytes: StateFlow<Int>,
    maxContentBytes: StateFlow<Int>,
    orchestratorConfig: StateFlow<OrchestratorConfig>,
    userSettings: UserSettings,
    onboardingProvider: OnboardingProvider,
    identityReader: IdentityReader,
    identityProvisioning: IdentityProvisioning,
    cryptoProvider: CryptoProvider,
    globalEventProjector: GlobalEventProjector,
    roomEventProjector: RoomEventProjector,
    roomRepository: RoomRepository,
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
) : OrchestratorRuntime {

    private val callLog = CallLogWriter(dagEngine, roomRepository, messageCarrier)

    override val calls = DefaultCallService(
        callCarrier = callCarrier,
        media = callMedia,
        log = callLog,
        localCallState = localCallState,
        roomRepository = roomRepository,
        roomChanges = roomEventProjector.stateChanges,
        localIdentity = localIdentity,
        config = orchestratorConfig,
        clock = clock,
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
        maxTextBytes = maxTextMessageBytes,
        maxContentBytes = maxContentBytes,
        orchestratorConfig = orchestratorConfig,
        outgoingAttachments = outgoingAttachments,
        localCallNodes = callLog.appended,
        roomEvents = roomEventProjector,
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

    override val config = DefaultConfigService(userSettings)

    override val rooms = DefaultRoomService(
        projector = roomEventProjector,
        roomRepository = roomRepository,
        messageRepository = messageRepository,
        pipeline = pipeline,
        dagEngine = dagEngine,
        identityReader = identityReader,
        localIdentity = localIdentity,
    )

    // Stateless (no StateFlow of its own, nothing to collect): no start/stop.
    override val account = DefaultAccountService(
        projector = globalEventProjector,
        localIdentity = localIdentity,
        identityReader = identityReader,
        identityProvisioning = identityProvisioning,
        onboardingState = onboardingProvider.state,
        metadata = metadata,
        attachments = outgoingAttachments,
        fileAccess = fileAccess,
        smallFileMaxBytes = smallFileMaxBytes,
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

    // Read-only roster: rows + router presence + fold events.
    override val identity = DefaultIdentityService(
        identityReader = identityReader,
        presence = presence,
        projector = globalEventProjector,
        orchestratorConfig = orchestratorConfig,
        metadata = metadata,
    )

    fun start(scope: CoroutineScope) {
        messaging.start(scope)
        calls.start(scope)
        rooms.start(scope)
        admin.start(scope)
        identity.start(scope)
    }

    suspend fun stop() {
        calls.stop()
        messaging.stop()
        rooms.stop()
        admin.stop()
        identity.stop()
    }
}
