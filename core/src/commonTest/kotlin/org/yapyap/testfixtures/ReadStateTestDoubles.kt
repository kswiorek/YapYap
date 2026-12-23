package org.yapyap.testfixtures

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.yapyap.crypto.identity.LocalIdentity
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.dag.DagEngine
import org.yapyap.orchestrator.fold.global.GlobalEventProjector
import org.yapyap.orchestrator.fold.room.RoomEventProjector
import org.yapyap.orchestrator.pipeline.InboundMessagePipeline
import org.yapyap.orchestrator.read.ReadPositions
import org.yapyap.orchestrator.read.ReadTipStore
import org.yapyap.orchestrator.read.ReadTracker
import org.yapyap.orchestrator.read.StoredReadPosition
import org.yapyap.orchestrator.read.UnreadWalk
import org.yapyap.orchestrator.store.PendingSyncRepository
import org.yapyap.orchestrator.sync.SyncCoordinator
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.ReadStatePayload
import org.yapyap.routing.message.FakeInboundMessagePipeline
import org.yapyap.routing.message.FakePendingSyncRepository
import org.yapyap.routing.router.MessageCarrier
import kotlin.time.Duration

/** [ReadTipStore] in memory. */
internal class InMemoryReadTipStore : ReadTipStore {
    private val stored = mutableMapOf<RoomId, StoredReadPosition>()

    override suspend fun position(roomId: RoomId): StoredReadPosition = stored[roomId] ?: StoredReadPosition.NOTHING
    override suspend fun positions(): Map<RoomId, StoredReadPosition> = stored.toMap()
    override suspend fun replace(roomId: RoomId, position: StoredReadPosition) {
        stored[roomId] = position
    }
}

/** [MessageCarrier] that records the read state sent, whether to linked devices only, and lets an own device link. */
internal class RecordingReadStateCarrier : NoopMessageCarrier() {
    data class Sent(val state: ReadStatePayload, val linkedOnly: Boolean)

    val sent = mutableListOf<Sent>()
    var settled = 0
    override val ownDeviceLinks = MutableSharedFlow<Unit>(extraBufferCapacity = 8)

    /** Whether every other device of the account has a link. */
    var allLinked = false

    /** Set to make the next sends fail. */
    var failure: Exception? = null

    override suspend fun sendReadState(state: ReadStatePayload, linkedOnly: Boolean): Boolean {
        failure?.let { throw it }
        sent += Sent(state, linkedOnly)
        return allLinked || !linkedOnly
    }

    override suspend fun settle(ackWait: Duration) {
        settled++
    }
}

/** A [ReadTracker] over [messages], with everything a test doesn't care about left quiet. */
internal fun readTracker(
    messages: FakeMessageRepository,
    rooms: FakeRoomRepository,
    localIdentity: LocalIdentity,
    positions: ReadPositions? = null,
    pipeline: InboundMessagePipeline,
    dagEngine: DagEngine,
    roomEvents: RoomEventProjector = NoopRoomEventProjector(),
    globalEvents: GlobalEventProjector = NoopGlobalEventProjector(),
    pendingSyncs: PendingSyncRepository = FakePendingSyncRepository(),
    syncCoordinator: SyncCoordinator = RecordingSyncCoordinator(),
    messageCarrier: MessageCarrier = NoopMessageCarrier(),
    config: OrchestratorConfig = OrchestratorConfig(),
): ReadTracker {
    val configs = MutableStateFlow(config)
    val walk = UnreadWalk(messages, configs)
    return ReadTracker(
        positions = positions ?: ReadPositions(InMemoryReadTipStore()),
        walk = walk,
        messages = messages,
        rooms = rooms,
        pendingSyncs = pendingSyncs,
        pipeline = pipeline,
        dagEngine = dagEngine,
        roomEvents = roomEvents,
        globalEvents = globalEvents,
        syncCoordinator = syncCoordinator,
        messageCarrier = messageCarrier,
        localIdentity = localIdentity,
        config = configs,
    )
}

/** A [ReadTracker] that never has anything unread, for a test that needs one only to exist. */
internal fun quietReadTracker(): ReadTracker = readTracker(
    messages = FakeMessageRepository(),
    rooms = FakeRoomRepository(),
    localIdentity = FakeIdentityResolver(AccountId("quiet-account"), PeerId("quiet-device")),
    pipeline = FakeInboundMessagePipeline(),
    dagEngine = FakeDagEngine(),
)
