package org.yapyap.orchestrator.call

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.fold.room.RoomStateChange
import org.yapyap.orchestrator.runtime.call.DefaultCallService
import org.yapyap.orchestrator.runtime.call.LocalCallState
import org.yapyap.orchestrator.space.SpaceViewReader
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.LocalSourceId
import org.yapyap.protocol.RemoteStreamId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.CallFlags
import org.yapyap.protocol.envelopes.CallPresenceState
import org.yapyap.protocol.envelopes.CallVideoLimit
import org.yapyap.protocol.envelopes.CallWatch
import org.yapyap.protocol.envelopes.SourceKind
import org.yapyap.protocol.envelopes.SystemPayload
import org.yapyap.routing.router.CallHandle
import org.yapyap.routing.router.CallInbound
import org.yapyap.routing.router.OwnDevices
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.testfixtures.FakeOwnDevices
import org.yapyap.testfixtures.FakeRoomRepository
import org.yapyap.testfixtures.FakeSpaceRepository
import org.yapyap.testfixtures.NoopRoomEventProjector
import org.yapyap.testfixtures.virtualClock
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** A started [DefaultCallService] on recording doubles, with its clock following the test's virtual time. */
internal class CallHarness(
    private val scope: TestScope,
    local: AccountId,
    val rooms: FakeRoomRepository,
    config: OrchestratorConfig = OrchestratorConfig(),
    spaces: FakeSpaceRepository = FakeSpaceRepository(),
    val clock: Clock = scope.virtualClock(),
    otherDevices: OwnDevices? = null,
) {
    val carrier = RecordingCallCarrier()
    val media = RecordingCallMedia()
    val log = RecordingCallLog()
    val config = MutableStateFlow(config)
    val roomChanges = MutableSharedFlow<RoomStateChange>(extraBufferCapacity = 64)

    /** The account's other devices, unless [otherDevices] replaces them. */
    val ownDevices = FakeOwnDevices()

    val service = DefaultCallService(
        callCarrier = carrier,
        ownDevices = otherDevices ?: ownDevices,
        media = media,
        log = log,
        localCallState = LocalCallState(rooms, clock, this.config),
        roomRepository = rooms,
        roomChanges = roomChanges,
        localIdentity = FakeIdentities(localAccountId = local),
        config = this.config,
        clock = clock,
        spaceViews = SpaceViewReader(rooms, spaces, DefaultCryptoProvider()),
        roomEvents = NoopRoomEventProjector(),
    )

    init {
        service.start(scope.backgroundScope)
        settle()
    }

    fun settle() = scope.runCurrent()

    fun advanceSeconds(seconds: Int) {
        scope.advanceTimeBy(seconds.seconds)
        scope.runCurrent()
    }

    suspend fun inbound(event: CallInbound) {
        carrier.emit(event)
        settle()
    }

    /** Replaces the received streams the carrier reports, as the router would after a stream event. */
    fun setStreams(vararg byHandle: Pair<CallHandle, Map<RemoteStreamId, SourceKind>>) {
        carrier.inboundStreams.value = byHandle.toMap()
        settle()
    }

    /** A source the GUI opened, such as a camera. */
    fun openSource(): LocalSourceId = LocalSourceId(Uuid.random()).also { media.openSources += it }
}

/** A presence packet from [account]'s device number [device]. */
internal fun presence(
    account: AccountId,
    handle: CallHandle,
    roomId: RoomId,
    receivedAt: Instant,
    state: CallPresenceState = CallPresenceState.JOINED,
    joinedAgoMillis: Long = 0,
    flags: CallFlags = CallFlags(),
    intervalMillis: Int = 15_000,
    device: Int = 1,
    watching: List<CallWatch> = emptyList(),
    receiving: CallVideoLimit = CallVideoLimit(),
    sentAt: Instant = receivedAt,
): CallInbound.Presence = CallInbound.Presence(
    account = account,
    handle = handle,
    device = deviceIdOf(device),
    presence = SystemPayload.CallPresence(
        roomId = roomId,
        state = state,
        joinedAgoMillis = joinedAgoMillis,
        flags = flags,
        watching = watching,
        receiving = receiving,
        intervalMillis = intervalMillis,
        sentAt = sentAt,
    ),
    receivedAt = receivedAt,
)
