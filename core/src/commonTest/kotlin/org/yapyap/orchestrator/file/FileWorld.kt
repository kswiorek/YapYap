@file:OptIn(ExperimentalCoroutinesApi::class)

package org.yapyap.orchestrator.file

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.io.files.Path
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.dag.IngestResult
import org.yapyap.orchestrator.file.io.FileAccess
import org.yapyap.orchestrator.file.receive.ReceiveEngine
import org.yapyap.orchestrator.file.receive.ReceivePaths
import org.yapyap.orchestrator.store.MessageRepository
import org.yapyap.orchestrator.store.MetadataReader
import org.yapyap.orchestrator.sync.DefaultRoomVisibility
import org.yapyap.persistence.ChatWorld
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.FileId
import org.yapyap.protocol.LargeFileAbortReason
import org.yapyap.protocol.blockSizeFor
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.FileManifest
import org.yapyap.routing.file.port.FileCarrier
import org.yapyap.routing.file.port.FileEvent
import org.yapyap.routing.file.port.FileReceiveEnd
import org.yapyap.routing.message.FakeInboundMessagePipeline
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.testfixtures.NoopFileCarrier
import org.yapyap.testfixtures.TempDirs
import org.yapyap.testfixtures.TestFileIds
import org.yapyap.testfixtures.TestFiles
import org.yapyap.testfixtures.TestStores
import org.yapyap.testfixtures.epochSeconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource

/**
 * One device's files: a temporary work directory, the platform's file access ([files]) and the app's stores on one
 * database, shared with the rooms and messages of [chat]. The file services are built over them when a test asks,
 * each with the real parts unless it names another. Close it from an `@AfterTest`.
 */
internal class FileWorld(
    /** Shared by the worlds of a test with several devices. */
    val clock: FakeClock = FakeClock(epochSeconds(10_000L)),
    /** Where the stores run; code under test that works on several threads needs a dispatcher of one thread. */
    dispatcher: CoroutineDispatcher = Dispatchers.Unconfined,
) : AutoCloseable {
    private val tempDirs = TempDirs()
    val crypto = DefaultCryptoProvider()
    val files = HookedFileAccess()
    val stores = TestStores(clock, dispatcher)
    val chat = ChatWorld(stores = stores)
    val config = MutableStateFlow(OrchestratorConfig())
    val work: Path = tempDirs.create("yapyap-files")
    val incomingDir = Path(work, "incoming")
    val storeDir = Path(work, "store")
    val paths = ReceivePaths(incomingDir)
    val carrier = RecordingFileCarrier()
    val pipeline = FakeInboundMessagePipeline()

    /** What the engines of [startEngine] announced. */
    val receiveEvents = mutableListOf<FileReceiveEvent>()
    val readyFiles: List<FileId> get() = receiveEvents.filterIsInstance<FileReceiveEvent.Ready>().map { it.fileId }
    val failedFiles get() = receiveEvents.filterIsInstance<FileReceiveEvent.Failed>().map { it.fileId to it.reason }

    val store: DefaultFileStore by lazy { fileStore() }
    val plaintext: DefaultFilePlaintextSource by lazy {
        DefaultFilePlaintextSource(stores.fileDescriptors, store, files, crypto)
    }

    override fun close() {
        stores.close()
        tempDirs.deleteAll()
    }

    fun fileStore(
        access: FileAccess = files,
        descriptors: FileDescriptorStore = stores.fileDescriptors,
    ) = DefaultFileStore(descriptors, crypto, access, storeDir, clock)

    /**
     * A receive engine over the world, recovered as at the node's start and with its events collected in
     * [receiveEvents]. Calling it again after [ReceiveEngine.closeHandles] is a restart.
     */
    suspend fun startEngine(
        scope: TestScope,
        receives: FileReceiveStore = stores.fileReceives,
        fileStore: FileStore = store,
        pullRows: PendingFilePullReader = stores.pendingFilePulls,
    ): ReceiveEngine {
        files.createDirectories(incomingDir)
        files.createDirectories(storeDir)
        val engine = ReceiveEngine(
            receives = receives,
            descriptors = stores.fileDescriptors,
            pullRows = pullRows,
            crypto = crypto,
            files = files,
            paths = paths,
            config = config,
            fileStore = fileStore,
            clock = clock,
        )
        scope.backgroundScope.launch(UnconfinedTestDispatcher(scope.testScheduler)) {
            engine.receiveEvents.collect { receiveEvents += it }
        }
        engine.recoverNow(clock.now())
        return engine
    }

    fun pullCoordinator(
        engine: ReceiveEngine,
        events: Flow<FileReceiveEvent> = engine.receiveEvents,
        media: MetadataReader = stores.metadata,
        mediaChanges: Flow<Unit> = emptyFlow(),
        mediaMaxBytes: Long = Long.MAX_VALUE,
        timeSource: TimeSource = TestTimeSource(),
        fileCarrier: FileCarrier = carrier,
    ) = DefaultFilePullCoordinator(
        pending = stores.pendingFilePulls,
        receives = stores.fileReceives,
        descriptors = stores.fileDescriptors,
        control = engine,
        fileStore = store,
        fileCarrier = fileCarrier,
        pipeline = pipeline,
        receiveEvents = events,
        config = config,
        media = media,
        rooms = stores.rooms,
        localIdentity = FakeIdentities(localAccountId = chat.me),
        mediaChanges = mediaChanges,
        mediaMaxBytes = MutableStateFlow(mediaMaxBytes),
        clock = clock,
        timeSource = timeSource,
    )

    fun requestSource(
        engine: ReceiveEngine,
        messages: MessageRepository = stores.messages,
        account: AccountId = chat.me,
    ) = DefaultFileRequestSource(
        messages = messages,
        visibility = DefaultRoomVisibility(messages, stores.rooms),
        receives = stores.fileReceives,
        descriptors = stores.fileDescriptors,
        localIdentity = FakeIdentities(localAccountId = account),
        coverage = engine,
        media = stores.metadata,
        rooms = stores.rooms,
    )

    /** Stores [message] and hands it on as the pipeline does with one that arrived. */
    suspend fun ingest(message: DagPayload) {
        chat.store(message)
        pipeline.emit(IngestResult.Inserted(message))
    }

    /** A file the user has on disk, outside the store. */
    fun source(name: String, bytes: ByteArray): Path = Path(work, name).also { TestFiles.write(it, bytes) }

    /** [totalBytes] of content that differs by [seed]. */
    fun bytes(totalBytes: Int, seed: Int = 0): ByteArray = ByteArray(totalBytes) { (it * 7 + seed).toByte() }

    /** The manifest a sender of [bytes] would offer. */
    suspend fun manifestFor(bytes: ByteArray, fileName: String = "file.bin"): FileManifest {
        val totalBytes = bytes.size.toLong()
        val blockSize = blockSizeFor(totalBytes)
        val hashes = TestFileIds.blockHashesForBytes(crypto, bytes, blockSize)
        val fileId = FileIds.fileIdForBlocks(crypto, totalBytes, blockSize, hashes)
        return FileManifest(fileId, totalBytes, blockSize, hashes, fileName, null)
    }

    /** A manifest with no block list, for rows whose bytes are never checked. */
    fun unhashedManifest(fileId: FileId, totalBytes: Long = 1_000L) =
        FileManifest(fileId, totalBytes, 1024 * 1024, emptyList(), "img.jpg", "image/jpeg")

    fun receiveRow(
        manifest: FileManifest,
        status: FileReceiveStatus,
        contiguousBytes: Long = 0L,
        hashMismatches: Int = 0,
        at: Instant = clock.now(),
    ) = FileReceiveRow(manifest, status, contiguousBytes, hashMismatches, createdAt = at, updatedAt = at)

    fun descriptor(
        manifest: FileManifest,
        status: FileDescriptorStatus = FileDescriptorStatus.HELD,
        source: FileSource = FileSource.LocalPath(Path(work, "nowhere")),
        storage: FileStorage = FileStorage.COPY,
        at: Instant = clock.now(),
    ) = FileDescriptor(manifest, storage, source, status, at)

    /** A receive under way with a staged chunk and its `.part`, as a delete or a crash finds it. */
    suspend fun stageReceive(manifest: FileManifest) {
        stores.fileReceives.upsert(receiveRow(manifest, FileReceiveStatus.IN_FLIGHT))
        stores.fileReceives.stageChunks(
            manifest.fileId,
            listOf(StagedRange(0L, 100L, ByteArray(100))),
            FileReceiveStatus.IN_FLIGHT,
            clock.now() + 1.seconds,
        )
        TestFiles.write(paths.part(manifest.fileId), ByteArray(100))
    }
}

/** A file carrier that records what the orchestrator asked of routing; tests emit [events] to it. */
internal class RecordingFileCarrier : NoopFileCarrier() {
    val events = MutableSharedFlow<FileEvent>(extraBufferCapacity = 64)
    override val fileEvents: Flow<FileEvent> = events

    /** (file, immediate) of every [startFilePull]. */
    val started = mutableListOf<Pair<FileId, Boolean>>()
    val aborted = mutableListOf<FileId>()
    val ends = mutableListOf<Pair<FileId, FileReceiveEnd>>()
    val pushes = mutableListOf<Pair<FileId, AccountId>>()

    /** Runs after a push is recorded: hold it or fail it. */
    var onPush: suspend (FileId, AccountId) -> Unit = { _, _ -> }

    override suspend fun startFilePull(fileId: FileId, immediate: Boolean) {
        started += fileId to immediate
    }

    override suspend fun abortLargeFile(fileId: FileId, reason: LargeFileAbortReason) {
        aborted += fileId
    }

    override suspend fun endIncoming(fileId: FileId, end: FileReceiveEnd) {
        ends += fileId to end
    }

    override suspend fun pushFile(fileId: FileId, target: AccountId) {
        pushes += fileId to target
        onPush(fileId, target)
    }
}
