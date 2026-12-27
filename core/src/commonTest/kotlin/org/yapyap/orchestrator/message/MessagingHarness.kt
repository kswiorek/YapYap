package org.yapyap.orchestrator.message

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.io.files.Path
import org.yapyap.crypto.e2ee.testMessageLimits
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.dag.DefaultDagEngine
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.file.FileSource
import org.yapyap.orchestrator.file.OutgoingAttachments
import org.yapyap.orchestrator.file.PrepareResult
import org.yapyap.orchestrator.fold.room.RoomStateChange
import org.yapyap.orchestrator.pipeline.DefaultInboundMessagePipeline
import org.yapyap.orchestrator.read.ReadPositions
import org.yapyap.orchestrator.runtime.message.DefaultMessagingService
import org.yapyap.orchestrator.runtime.message.Message
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.orchestrator.runtime.message.PickedFile
import org.yapyap.orchestrator.runtime.message.RoomMessageWindow
import org.yapyap.persistence.ChatWorld
import org.yapyap.persistence.FixtureDevicePeerId
import org.yapyap.persistence.maskOf
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.FileId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.envelopes.CallChange
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.MarkOp
import org.yapyap.protocol.envelopes.MessageAttachment
import org.yapyap.protocol.envelopes.RoomEventPayload
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.testfixtures.FakeLocalConfirmation
import org.yapyap.testfixtures.FakeSignatureProvider
import org.yapyap.testfixtures.NoDirectRooms
import org.yapyap.testfixtures.NoopRoomEventProjector
import org.yapyap.testfixtures.RecordingMessageCarrier
import org.yapyap.testfixtures.RecordingOutgoingAttachments
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.testfixtures.readTracker
import org.yapyap.testfixtures.virtualClock
import kotlin.time.Duration
import kotlin.uuid.Uuid

/** Runs [body] against a started [MessagingHarness] whose room holds the local and the remote account. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun messagingTest(
    maxTextMessageBytes: Int = testMessageLimits().maxTextMessageBytes,
    maxContentBytes: Int = testMessageLimits().maxContentBytes,
    body: suspend MessagingHarness.() -> Unit,
): TestResult = runTest(UnconfinedTestDispatcher()) {
    MessagingHarness(this, maxTextMessageBytes, maxContentBytes).use {
        it.start()
        it.body()
    }
}

/**
 * The messaging service over the app's real stores, DAG engine and inbound pipeline: the test plays the network through
 * [carrier] and seeds history with the `seed*` functions, which store nodes the way ingest would without notifying.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class MessagingHarness(
    private val scope: TestScope,
    maxTextMessageBytes: Int,
    maxContentBytes: Int,
) : AutoCloseable {
    val world = ChatWorld()
    val roomId: RoomId = world.room
    val localAccount: AccountId = world.me
    val remoteAccount = AccountId("msg-remote-account")
    val stranger = AccountId("msg-stranger")

    val backgroundScope get() = scope.backgroundScope
    val clock = scope.virtualClock(epochSeconds(1_000_000L))
    val carrier = RecordingMessageCarrier()
    val roomEvents = RecordingRoomEventProjector()
    val files = ScriptedOutgoingAttachments()
    val localCallNodes = MutableSharedFlow<DagPayload.Call>(extraBufferCapacity = 64)

    private val identities = FakeIdentities(localDeviceId = FixtureDevicePeerId, localAccountId = localAccount)
    val dagEngine = DefaultDagEngine(
        messageRepository = world.messages,
        causalHoldRepository = world.causalHolds,
        roomRepository = world.rooms,
        directRooms = NoDirectRooms,
        identityReader = FakeLocalConfirmation(),
        localIdentity = identities,
        clock = clock,
        signatureProvider = FakeSignatureProvider(),
        cryptoProvider = DefaultCryptoProvider(),
    )
    private val pipeline = DefaultInboundMessagePipeline(carrier, dagEngine)
    val service = DefaultMessagingService(
        dagEngine = dagEngine,
        messageCarrier = carrier,
        pipeline = pipeline,
        roomRepository = world.rooms,
        messageRepository = world.messages,
        deliveryRepository = world.deliveries,
        causalHoldRepository = world.causalHolds,
        localIdentity = identities,
        maxTextMessageBytes = maxTextMessageBytes,
        maxContentBytes = maxContentBytes,
        orchestratorConfig = MutableStateFlow(OrchestratorConfig()),
        outgoingAttachments = files,
        localCallNodes = localCallNodes,
        roomEvents = roomEvents,
        readTracker = readTracker(
            world.messages,
            world.rooms,
            identities,
            positions = ReadPositions(world.readTips),
            pipeline = pipeline,
            dagEngine = dagEngine,
            pendingSyncs = world.pendingSyncs,
        ),
    )

    /** The accounts messages were pushed to, in order. */
    val sentTargets: List<AccountId> get() = carrier.sent.map { it.target }

    suspend fun start() {
        world.join(localAccount)
        world.join(remoteAccount)
        pipeline.start(scope.backgroundScope)
        service.start(scope.backgroundScope)
        scope.runCurrent()
    }

    override fun close() = world.close()

    /** A space's control room, where the fold gives every member READ only. */
    suspend fun controlRoom(localRole: RoomMemberRole): RoomId {
        val control = world.addRoom(RoomType.SPACE_CONTROL)
        world.join(localAccount, control, maskOf(AccessBit.READ), role = localRole)
        world.join(remoteAccount, control, maskOf(AccessBit.READ))
        return control
    }

    fun advanceUntilIdle() = scope.advanceUntilIdle()

    fun passTime(duration: Duration) {
        scope.advanceTimeBy(duration)
        scope.runCurrent()
    }

    suspend fun receive(payload: DagPayload) = carrier.incomingMessages.emit(payload)

    /** Every node stored in the room. */
    suspend fun stored(room: RoomId = roomId): List<DagPayload> = world.messages.findAllInRoom(room).map { it.payload }

    /** A node of the remote account as it arrives over the network; not stored. */
    fun incomingText(
        text: String,
        prevIds: List<MessageId>,
        sender: AccountId = remoteAccount,
        id: MessageId? = null,
        tick: Long = 1_000_000L,
    ): DagPayload.Text = world.text(sender, prevIds, at = tick, body = text).let { if (id == null) it else it.copy(messageId = id) }

    suspend fun seedText(
        sender: AccountId,
        text: String,
        tick: Long,
        state: VerificationState = VerificationState.VERIFIED,
        threadRoot: MessageId? = null,
        prevIds: List<MessageId> = emptyList(),
    ): DagPayload.Text = world.store(world.text(sender, prevIds, at = tick, body = text, threadRoot = threadRoot), state)

    /** [count] messages `m1..m<count>` of the remote account, one second apart. */
    suspend fun seedRun(count: Int, threadRoot: MessageId? = null): List<DagPayload.Text> =
        (1..count).map { seedText(remoteAccount, "m$it", tick = it.toLong(), threadRoot = threadRoot) }

    /** A removal node (a RoomEvent has no display item) and what the fold commits for it. */
    suspend fun seedRemoval(target: AccountId, parents: List<MessageId>, tick: Long): DagPayload.RoomEvent {
        val removal = world.store(
            world.roomEvent(
                parents = parents,
                eventBytes = RoomEventPayload.MemberRemove(target, null).encode(),
                at = tick,
            ),
        )
        world.remove(target, removal.messageId)
        return removal
    }

    /** What the fold commits when a removed account is added back. */
    suspend fun reAdd(account: AccountId) {
        world.join(account)
        world.clearBoundaries()
    }

    fun call(
        change: CallChange,
        tick: Long,
        prev: List<MessageId> = emptyList(),
        sender: AccountId = remoteAccount,
    ): DagPayload.Call = world.call(sender, prev, at = tick).copy(change = change)

    suspend fun seedCall(change: CallChange, tick: Long, prev: List<MessageId> = emptyList()): DagPayload.Call =
        world.store(call(change, tick, prev))

    suspend fun seedReaction(sender: AccountId, target: MessageId, key: String, tick: Long): DagPayload.Reaction =
        world.store(world.reaction(target, sender, listOf(target), key = key, at = tick))

    suspend fun seedPin(sender: AccountId, target: MessageId, tick: Long): DagPayload.Pin =
        world.store(world.pin(target, sender, listOf(target), op = MarkOp.ADD, at = tick))

    fun picked(name: String, mimeType: String? = null, keepCopy: Boolean = true) =
        PickedFile(name, mimeType, FileSource.LocalPath(Path("/tmp/$name")), keepCopy)

    fun withFiles(content: String, vararg names: String) = Message(content, pickedFiles = names.map { picked(it) })

    fun texts(window: RoomMessageWindow): List<String> =
        window.displayItems.value.map { (it as MessageDisplayItem.Text).text }

    fun callLines(window: RoomMessageWindow): List<MessageDisplayItem.Call> =
        window.displayItems.value.filterIsInstance<MessageDisplayItem.Call>()
}

/** The shared recording attachments with a scripted [prepare], real size estimates and a hook on [startPushes]. */
internal class ScriptedOutgoingAttachments(
    val recorded: RecordingOutgoingAttachments = RecordingOutgoingAttachments(),
) : OutgoingAttachments by recorded {
    /** One result per picked file, in input order; may report progress while it works. */
    var prepareResult: suspend (
        files: List<PickedFile>,
        onProgress: (index: Int, hashedBytes: Long, totalBytes: Long) -> Unit,
    ) -> List<PrepareResult> = { files, _ -> files.map { PrepareResult.Prepared(preparedAttachment(it)) } }
    var onStartPushes: () -> Unit = {}

    var prepareCalls = 0
        private set
    var started = false
        private set

    override fun start(scope: CoroutineScope) {
        started = true
    }

    override fun estimatedEncodedBytes(files: List<PickedFile>): Int =
        files.sumOf { MessageAttachment.encodedSizeFor(it.fileName, it.mimeType, hasPixelSize = false) }

    override suspend fun prepare(
        files: List<PickedFile>,
        onProgress: (index: Int, hashedBytes: Long, totalBytes: Long) -> Unit,
    ): List<PrepareResult> {
        prepareCalls++
        return prepareResult(files, onProgress).also { results ->
            results.forEachIndexed { index, result ->
                if (result is PrepareResult.Prepared) {
                    onProgress(index, result.attachment.totalBytes, result.attachment.totalBytes)
                }
            }
        }
    }

    override suspend fun startPushes(fileIds: Collection<FileId>, members: Collection<AccountId>) {
        onStartPushes()
        recorded.startPushes(fileIds, members)
    }
}

internal fun preparedAttachment(picked: PickedFile, totalBytes: Long = 1024L) = MessageAttachment(
    FileId("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"),
    picked.fileName, picked.mimeType, totalBytes,
)

internal class RecordingRoomEventProjector : NoopRoomEventProjector() {
    override val stateChanges = MutableSharedFlow<RoomStateChange>(extraBufferCapacity = 64)
    val pins = mutableListOf<Triple<RoomId, MessageId, MarkOp>>()

    override suspend fun publishPin(roomId: RoomId, target: MessageId, op: MarkOp): MessageId {
        pins += Triple(roomId, target, op)
        return MessageId(Uuid.random())
    }
}
