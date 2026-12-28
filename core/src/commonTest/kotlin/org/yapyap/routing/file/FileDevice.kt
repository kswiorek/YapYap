package org.yapyap.routing.file

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.files.Path
import org.yapyap.crypto.e2ee.TestPeerIdentity
import org.yapyap.crypto.primitives.CryptoProvider
import org.yapyap.orchestrator.file.FileDescriptor
import org.yapyap.orchestrator.file.FileReceiveEvent
import org.yapyap.orchestrator.file.FileSource
import org.yapyap.orchestrator.file.FileUserControl
import org.yapyap.orchestrator.file.FileWorld
import org.yapyap.orchestrator.file.receive.ReceiveEngine
import org.yapyap.orchestrator.runtime.file.DefaultFileTransferService
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.FileId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.routing.file.port.FileIngestPort
import org.yapyap.routing.file.port.FileRequestSource
import org.yapyap.routing.router.FakeFilePorts
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.testfixtures.TestFiles
import org.yapyap.testfixtures.importHeld
import kotlin.time.Duration.Companion.seconds

/** A device as the others of a file test know it. */
internal class FileMember(val account: AccountId, val peer: TestPeerIdentity, val endpoint: TorEndpoint?)

/** The identity of [self] in a network of [self] and [others], knowing the keys and endpoints of all. */
internal fun fileIdentities(self: FileMember, others: List<FileMember>, crypto: CryptoProvider) = FakeIdentities(
    localDeviceId = self.peer.device.deviceId,
    localAccountId = self.account,
    devices = others.groupBy({ it.account }, { it.peer.device.deviceId }),
    local = self.peer,
    peers = others.map { it.peer },
    torEndpoints = buildMap { others.forEach { other -> other.endpoint?.let { put(other.peer.device.deviceId, it) } } },
    crypto = crypto,
)

/**
 * One device's side of files below its router, on real threads: a [FileWorld] with its receive engine running and the
 * app's request source. A router is built over [ports] and [FileWorld.plaintext].
 */
internal class FileDevice private constructor(
    val world: FileWorld,
    val engine: ReceiveEngine,
    val requests: FileRequestSource,
    private val scope: CoroutineScope,
) {
    val ports: FakeFilePorts = object : FakeFilePorts, FileIngestPort by engine, FileRequestSource by requests {
        override suspend fun heldCoverage(fileId: FileId) = requests.heldCoverage(fileId)
    }

    private val ready = MutableStateFlow(emptySet<FileId>())

    /** The GUI's view of this device's files. */
    fun transfers(control: FileUserControl = NoUserControl) = DefaultFileTransferService(
        descriptors = world.stores.fileDescriptors,
        receives = world.stores.fileReceives,
        pulls = world.stores.pendingFilePulls,
        messages = world.stores.messages,
        files = world.files,
        control = control,
        changes = listOf(world.stores.fileDescriptors, world.stores.fileReceives, world.stores.pendingFilePulls),
    )

    suspend fun import(bytes: ByteArray, fileName: String): FileDescriptor = world.store.importHeld(
        source = FileSource.LocalPath(world.source(fileName, bytes)),
        fileName = fileName,
        mimeType = "application/octet-stream",
        keepCopy = true,
    )

    /** Where the store keeps the file. */
    fun storePath(fileId: FileId) = Path(world.storeDir, fileId.value)

    fun stored(fileId: FileId): ByteArray = TestFiles.read(storePath(fileId))

    /** Waits for the engine to announce the file, saying how far it got if it never does. */
    suspend fun awaitReady(fileId: FileId) {
        if (withTimeoutOrNull(60.seconds) { ready.first { fileId in it } } != null) return
        val row = world.stores.fileReceives.find(fileId)
        throw AssertionError(
            "file did not arrive: status=${row?.status} P=${row?.contiguousBytes} mismatches=${row?.hashMismatches}",
        )
    }

    suspend fun close() {
        scope.coroutineContext[Job]?.cancelAndJoin()
        world.close()
    }

    private object NoUserControl : FileUserControl {
        override suspend fun downloadFile(fileId: FileId) = error("not used")
        override suspend fun cancelDownload(fileId: FileId) = error("not used")
        override suspend fun deleteFile(fileId: FileId) = error("not used")
    }

    companion object {
        suspend fun start(account: AccountId, clock: FakeClock): FileDevice {
            val world = FileWorld(clock, Dispatchers.Default.limitedParallelism(1))
            world.files.createDirectories(world.incomingDir)
            world.files.createDirectories(world.storeDir)
            val engine = ReceiveEngine(
                receives = world.stores.fileReceives,
                descriptors = world.stores.fileDescriptors,
                pullRows = world.stores.pendingFilePulls,
                crypto = world.crypto,
                files = world.files,
                paths = world.paths,
                config = world.config,
                fileStore = world.store,
                clock = clock,
            )
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val device = FileDevice(world, engine, world.requestSource(engine, account = account), scope)
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                engine.receiveEvents.collect { event ->
                    if (event is FileReceiveEvent.Ready) device.ready.update { it + event.fileId }
                }
            }
            engine.start(scope)
            return device
        }
    }
}
