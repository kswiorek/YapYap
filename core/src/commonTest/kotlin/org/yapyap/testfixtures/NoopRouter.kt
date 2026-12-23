package org.yapyap.testfixtures

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.SyncId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.BootstrapPayload
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.ReadStatePayload
import org.yapyap.protocol.envelopes.SpaceOfferPayload
import org.yapyap.routing.file.port.FileCarrier
import org.yapyap.routing.router.AccountPushReport
import org.yapyap.routing.router.AccountReach
import org.yapyap.routing.router.Audience
import org.yapyap.routing.router.BootstrapAck
import org.yapyap.routing.router.BootstrapCarrier
import org.yapyap.routing.router.BootstrapPacketEvent
import org.yapyap.routing.router.CallCarrier
import org.yapyap.routing.router.DirectLinkStatus
import org.yapyap.routing.router.LocalPushGateway
import org.yapyap.routing.router.LocalTransportStatus
import org.yapyap.routing.router.MessageAck
import org.yapyap.routing.router.MessageCarrier
import org.yapyap.routing.router.NodeActivity
import org.yapyap.routing.router.OwnDevices
import org.yapyap.routing.router.PingFrontiers
import org.yapyap.routing.router.Presence
import org.yapyap.routing.router.RelayStatus
import org.yapyap.routing.router.Router
import org.yapyap.routing.router.TypingIndicatorEvent
import kotlin.time.Duration
import kotlin.time.Instant

/** [MessageCarrier] that does nothing; tests override what they observe or drive. */
internal open class NoopMessageCarrier : MessageCarrier {
    override val incomingMessages: Flow<DagPayload> = MutableSharedFlow()
    override val deliveries: Flow<MessageAck> = emptyFlow()
    override val typingIndicators: Flow<TypingIndicatorEvent> = MutableSharedFlow()
    override val frontiers: Flow<PingFrontiers> = emptyFlow()

    override suspend fun sendSpaceOffer(target: AccountId, offer: SpaceOfferPayload.Offer): AccountPushReport =
        AccountPushReport(devicesTotal = 1, devicesQueued = 1, devicesDeferred = 0, devicesFailed = 0)

    override suspend fun sendMessage(
        target: AccountId,
        payload: DagPayload,
        audience: Audience,
        wakeOnOffline: Boolean,
    ): AccountPushReport =
        AccountPushReport(devicesTotal = 1, devicesQueued = 1, devicesDeferred = 0, devicesFailed = 0)

    override val ownDeviceLinks: Flow<Unit> = emptyFlow()
    override suspend fun sendReadState(state: ReadStatePayload, linkedOnly: Boolean): Boolean = true
    override suspend fun settle(ackWait: Duration) = Unit

    override suspend fun sendTypingIndicator(targets: Collection<AccountId>, roomId: RoomId, interval: Duration) = Unit

    override suspend fun startSync(syncId: SyncId, firstAttemptAt: Instant) = Unit
    override suspend fun endSync(syncId: SyncId) = Unit

    override suspend fun reopenSync(syncId: SyncId, account: AccountId) = Unit

    override suspend fun relayStatus(): RelayStatus = RelayStatus(heldMessages = 0, heldBytes = 0, deliveredMessages = 0)
}

/** [BootstrapCarrier] that does nothing. */
internal open class NoopBootstrapCarrier : BootstrapCarrier {
    override val bootstrapPackets: Flow<BootstrapPacketEvent> = MutableSharedFlow()
    override val deliveries: Flow<BootstrapAck> = emptyFlow()

    override suspend fun sendBootstrap(
        payload: BootstrapPayload,
        target: PeerId,
        targetEndpoint: TorEndpoint?,
        sharedSecret: ByteArray?,
    ) = Unit
}

/** [Presence] with nobody online. */
internal open class NoopPresence : Presence {
    override val unwakeableAccounts: StateFlow<Set<AccountId>> = MutableStateFlow(emptySet())
    override val onlineAccounts: Flow<Set<AccountId>> = emptyFlow()
    override val localTransportStatus: StateFlow<LocalTransportStatus> =
        MutableStateFlow(LocalTransportStatus.WarmingUp)
    override val directLinkStatus: StateFlow<DirectLinkStatus> = MutableStateFlow(DirectLinkStatus.UNKNOWN)
    override val activity: StateFlow<NodeActivity> = MutableStateFlow(NodeActivity())
    override suspend fun accountReach(accounts: Collection<AccountId>): Map<AccountId, AccountReach> = emptyMap()
    override fun localTorEndpoint(): TorEndpoint = TorEndpoint("local.onion", 80)
    override suspend fun announceOnline() = Unit
}

/** [Router] built from no-op services; pass the ones a test observes or drives. */
internal open class NoopRouter(
    override val messages: MessageCarrier = NoopMessageCarrier(),
    override val bootstrap: BootstrapCarrier = NoopBootstrapCarrier(),
    override val presence: Presence = NoopPresence(),
    override val files: FileCarrier = NoopFileCarrier(),
    override val calls: CallCarrier = NoopCallCarrier(),
    override val pushGateway: LocalPushGateway = RecordingLocalPushGateway(),
    override val ownDevices: OwnDevices = FakeOwnDevices(),
) : Router {
    override suspend fun start() = Unit
    override suspend fun stop() = Unit
    override fun isRunning(): Boolean = true
}
