package org.yapyap.routing.file

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withTimeout
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.protection.envelope.FileProtection
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.FileId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.SealKey
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.TransferId
import org.yapyap.protocol.envelopes.BinaryEnvelope
import org.yapyap.protocol.envelopes.FileHeader
import org.yapyap.protocol.envelopes.FileManifest
import org.yapyap.routing.file.inbound.FileInboundHandler
import org.yapyap.routing.file.inbound.FileServeHandler
import org.yapyap.routing.file.inbound.TargetSide
import org.yapyap.routing.file.large.LargeFileService
import org.yapyap.routing.file.port.FileAppendResult
import org.yapyap.routing.file.port.FileCoverage
import org.yapyap.routing.file.port.FileEvent
import org.yapyap.routing.file.port.FileIngestPort
import org.yapyap.routing.file.port.FileIngestResult
import org.yapyap.routing.file.port.FileOfferVerdict
import org.yapyap.routing.file.port.FilePlaintextSource
import org.yapyap.routing.file.port.FileRequestSource
import org.yapyap.routing.file.port.PlaintextRead
import org.yapyap.routing.file.port.PlaintextStream
import org.yapyap.routing.file.relay.RelayDoor
import org.yapyap.routing.file.relay.RelayForwards
import org.yapyap.routing.file.seal.SealRegistry
import org.yapyap.routing.file.transfer.TransferEngine
import org.yapyap.routing.link.LinkKeeper
import org.yapyap.routing.policy.DefaultSyncPeerPolicy
import org.yapyap.routing.policy.NoRelaySelection
import org.yapyap.routing.policy.RelaySelectionPolicy
import org.yapyap.routing.policy.SyncPeerPolicy
import org.yapyap.routing.router.FakeFilePlaintextSource
import org.yapyap.routing.router.FakeFilePorts
import org.yapyap.routing.router.FakeFileProtection
import org.yapyap.routing.router.KernelHarness
import org.yapyap.routing.router.OutboxOutcome
import org.yapyap.routing.router.RouterConfig
import org.yapyap.routing.router.TEST_CHUNK_BYTES
import org.yapyap.routing.router.passthroughProtections
import org.yapyap.routing.store.FileTransferStatus
import org.yapyap.routing.store.OutboxTag
import org.yapyap.routing.store.OutgoingTransfer
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.testfixtures.TestStores
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.transport.tor.RecordingTorTransport
import org.yapyap.transport.webrtc.RecordingWebRtcTransport
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

internal val fixtureFileId = FileId("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855")
internal val fixtureAccount = AccountId("file-push-account")
internal val localPeerId = PeerId("pusherlocaldeviceaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
internal val peerA = PeerId("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
internal val peerB = PeerId("bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")
internal val relay1 = PeerId("cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc")
internal val relay2 = PeerId("dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd")

/** A device that knows the devices of [accounts], with an endpoint for each it can [dial]. */
internal fun partIdentities(
    localId: PeerId,
    accounts: Map<AccountId, List<PeerId>>,
    relayDevices: Set<PeerId> = emptySet(),
    dial: Boolean = true,
) = FakeIdentities(
    localDeviceId = localId,
    localAccountId = AccountId("local-account"),
    devices = accounts,
    torEndpoints = if (dial) accounts.values.flatten().associateWith { TorEndpoint("${it.id}.onion", 80) } else emptyMap(),
).also { it.relayDevices += relayDevices }

/**
 * Scriptable receive/serve ports: one object for both the ingest side and the REQUEST side, so a
 * test can steer verdicts, results and coverage without wiring two fakes.
 */
internal class ScriptedFilePorts(
    var offerVerdict: FileOfferVerdict = FileOfferVerdict.Accept,
    var ingestResult: FileIngestResult = FileIngestResult.Staged(0, 0),
    var coverage: FileCoverage? = null,
    var totalBytes: Long? = null,
    var serveAllowed: Boolean = true,
) : FakeFilePorts {
    val offers = mutableListOf<FileManifest>()
    val ingests = mutableListOf<Triple<FileId, Long, ByteArray>>()
    val servedFor = mutableListOf<Pair<FileId, AccountId>>()

    override suspend fun checkOffer(offer: FileManifest): FileOfferVerdict {
        offers += offer
        return offerVerdict
    }

    override suspend fun ingest(
        fileId: FileId,
        byteOffset: Long,
        plaintext: ByteArray,
    ): FileIngestResult {
        ingests += Triple(fileId, byteOffset, plaintext)
        return ingestResult
    }

    override suspend fun append(fileId: FileId, offset: Long, bytes: ByteArray): FileAppendResult =
        FileAppendResult.Appended(offset + bytes.size)

    override suspend fun heldCoverage(fileId: FileId): FileCoverage? = coverage

    override suspend fun requestCandidates(fileId: FileId): List<AccountId> = emptyList()

    override suspend fun requestTotalBytes(fileId: FileId): Long? = totalBytes

    override suspend fun canServe(fileId: FileId, requester: AccountId): Boolean {
        servedFor += fileId to requester
        return serveAllowed
    }
}

/**
 * The file parts of one device, built from the production components over one [KernelHarness] and the real stores: a
 * test drives the part it is about and the others come with it. Nothing runs until a test calls its `runIn`. Protection
 * is passthrough, with a different key for every seal.
 */
internal class FileParts(
    val identity: FakeIdentities,
    val clock: FakeClock = FakeClock(epochSeconds(10_000)),
    val stores: TestStores = TestStores(clock),
    config: RouterConfig = RouterConfig(),
    val chunkSize: Int = TEST_CHUNK_BYTES,
    relaySelection: RelaySelectionPolicy = NoRelaySelection,
    fileProtection: FileProtection = DistinctKeyFileProtection(),
    val ports: ScriptedFilePorts = ScriptedFilePorts(),
    ingest: FileIngestPort = ports,
    private val requests: FileRequestSource = ports,
    val plaintext: FakeFilePlaintextSource = FakeFilePlaintextSource(),
    fetchPlaintext: FilePlaintextSource = plaintext,
    val webRtc: RecordingWebRtcTransport = RecordingWebRtcTransport(),
) {
    private val kernel = KernelHarness(
        identity = identity,
        stores = stores,
        tor = RecordingTorTransport(),
        webRtc = webRtc,
        clock = clock,
        config = config,
        protections = passthroughProtections(file = fileProtection),
        relaySelection = relaySelection,
        fileChunkSize = chunkSize,
    )
    val ctx = kernel.ctx
    val outbox = kernel.outbox
    val processor = kernel.processor
    val fileProtection get() = ctx.envelopeProtections.file
    val hopProtection get() = ctx.envelopeProtections.hop
    val localId: PeerId get() = identity.localDeviceId

    val sealStore = stores.fileSeals
    val transferStore = stores.fileTransfers
    val incomingStore = stores.fileIncoming
    val pullAttempts = stores.filePullAttempts
    val events = MutableSharedFlow<FileEvent>(extraBufferCapacity = 64)

    private val packets = FilePackets(ctx)
    val engine = TransferEngine(ctx, packets, transferStore, sealStore, incomingStore, plaintext, processor, outbox)
    val seals = SealRegistry(ctx, sealStore, transferStore, engine, plaintext, relaySelection, events)
    val forwards = RelayForwards(ctx, incomingStore, transferStore, engine)
    private val door = RelayDoor(ctx, packets, incomingStore, forwards)
    val largeFiles = LargeFileService(
        devices = ctx.devices,
        transport = webRtc,
        plaintext = fetchPlaintext,
        ingest = ingest,
        requests = requests,
        routerConfig = ctx.routerConfig,
        fileLimits = ctx.fileLimits,
        events = events,
        userTraffic = ctx.userTraffic,
        clock = clock,
    )

    /** A pull processor over these parts; [pulls] is the one the inbound handler reports to. */
    fun pullProcessor(
        peerPolicy: SyncPeerPolicy = DefaultSyncPeerPolicy(ctx),
        maxIdlePoll: Duration = 1.seconds,
        linkKeeper: LinkKeeper = kernel.torLinkKeeper,
        webRtcLinks: LinkKeeper = kernel.webRtcLinkKeeper,
    ) = FilePullProcessor(
        ctx = ctx,
        packets = packets,
        pullAttempts = pullAttempts,
        requests = requests,
        outboxProcessor = processor,
        peerPolicy = peerPolicy,
        maxIdlePoll = MutableStateFlow(maxIdlePoll),
        events = events,
        linkKeeper = linkKeeper,
        webRtcLinks = webRtcLinks,
        largeFiles = largeFiles,
    )

    val pulls by lazy { pullProcessor() }
    val target by lazy { TargetSide(ctx, packets, incomingStore, ingest, requests, pulls, processor) }
    val handler by lazy {
        FileInboundHandler(
            ctx = ctx,
            incomingStore = incomingStore,
            target = target,
            relay = door,
            engine = engine,
            seals = seals,
            serve = FileServeHandler(ctx, requests, seals),
        )
    }

    /** The rows in the outbox now, with their tags, in the order they were first stored. */
    suspend fun sent(): List<Pair<BinaryEnvelope, OutboxTag?>> =
        outbox.enqueued.distinctBy { it.packetId }.mapNotNull { envelope ->
            outbox.row(envelope.packetId)?.let { it.envelope to it.tag }
        }

    /** Chunk indices of the queued chunk rows, in queue order. */
    suspend fun chunkIndices(): List<Int> = sent().mapNotNull { (envelope, _) ->
        (FileHeader.decode(envelope.routingHeader) as? FileHeader.Chunk)?.chunkIndex
    }

    /** The queued offers. */
    suspend fun offerHeaders(): List<FileHeader.Offer> = sent().mapNotNull { (envelope, _) ->
        FileHeader.decode(envelope.routingHeader) as? FileHeader.Offer
    }

    /** Live outgoing transfers of [fixtureFileId] to [device]. */
    suspend fun transfersFor(device: PeerId): List<OutgoingTransfer> =
        allTransfers().filter { it.peer == device && it.status.isLive }

    /** All transfers of [fixtureFileId], live and ended. */
    suspend fun allTransfers(): List<OutgoingTransfer> =
        sealStore.byFile(fixtureFileId).flatMap { transferStore.bySeal(it.sealId) }

    suspend fun offerPacketOf(transferId: TransferId): Uuid {
        withTimeout(5.seconds) { while (transferStore.find(transferId)?.offerPacketId == null) delay(10.milliseconds) }
        return requireNotNull(transferStore.find(transferId)?.offerPacketId)
    }

    suspend fun ackOffer(transferId: TransferId, target: PeerId): OutboxOutcome.Acked =
        OutboxOutcome.Acked(OutboxTag.FileTransfer(transferId), target, offerPacketOf(transferId))

    /** Hands [outcome] to its transfer's session, as [FileService] routes a transfer's outcome. */
    suspend fun onOutcome(outcome: OutboxOutcome) =
        engine.onOutcome((outcome.tag as OutboxTag.FileTransfer).transferId, outcome)

    suspend fun awaitStatus(transferId: TransferId, vararg want: FileTransferStatus) {
        withTimeout(5.seconds) { while (transferStore.find(transferId)?.status !in want) delay(10.milliseconds) }
    }

    suspend fun awaitOffers(count: Int) {
        withTimeout(5.seconds) { while (offerHeaders().size < count) delay(10.milliseconds) }
    }
}

/** Passthrough file protection whose seal keys differ, so two seals of one file are two seals. */
internal class DistinctKeyFileProtection : FileProtection by FakeFileProtection() {
    private var nextKeyByte: Byte = 7

    override fun generateSealKey(): SealKey = SealKey(ByteArray(32) { nextKeyByte++ })
}

/** The parts of a sender holding [fixtureFileId] of [totalBytes], with [peerA] and [peerB] of [fixtureAccount]. */
internal fun senderParts(
    totalBytes: Long = 1024L * 1024,
    chunkSize: Int = TEST_CHUNK_BYTES,
    relaySelection: RelaySelectionPolicy = NoRelaySelection,
    config: RouterConfig = RouterConfig(),
    fileProtection: FileProtection = DistinctKeyFileProtection(),
    stores: TestStores? = null,
): FileParts {
    val bytes = ByteArray(totalBytes.toInt()) { (it * 7).toByte() }
    val plaintext = FakeFilePlaintextSource(
        describeImpl = {
            FileManifest(
                fileId = fixtureFileId,
                totalBytes = totalBytes,
                blockSize = 1024 * 1024,
                blockHashes = listOf(ByteArray(32) { 7 }),
                fileName = "photo.jpg",
                mimeType = "image/jpeg",
            )
        },
        openImpl = { _, fromOffset -> if (fromOffset > totalBytes) null else bytesStream(bytes, fromOffset.toInt()) },
    )
    val clock = FakeClock(epochSeconds(10_000))
    return FileParts(
        // No endpoints: a device is linked only when a test opens a link to it.
        identity = partIdentities(localPeerId, mapOf(fixtureAccount to listOf(peerA, peerB)), dial = false),
        clock = clock,
        stores = stores ?: TestStores(clock),
        config = config,
        chunkSize = chunkSize,
        relaySelection = relaySelection,
        fileProtection = fileProtection,
        plaintext = plaintext,
    )
}

/** [bytes] from [from] as a plaintext stream. */
internal fun bytesStream(bytes: ByteArray, from: Int): PlaintextStream = object : PlaintextStream {
    var position = from

    override suspend fun read(maxBytes: Int): PlaintextRead {
        if (position >= bytes.size) return PlaintextRead.Eof
        val end = minOf(bytes.size, position + maxBytes)
        return PlaintextRead.Bytes(bytes.copyOfRange(position, end)).also { position = end }
    }

    override fun close() = Unit
}

internal val inboundLocalId = PeerId("fi-local-device-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
internal val inboundRemoteId = PeerId("fi-remote-device-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")
internal val inboundRemoteAccount = AccountId("fi-remote-account")

/** The parts of a device that hears from [inboundRemoteId]. */
internal fun inboundParts(
    ports: ScriptedFilePorts = ScriptedFilePorts(),
    plaintext: FakeFilePlaintextSource = FakeFilePlaintextSource(),
    chunkSize: Int = TEST_CHUNK_BYTES,
    fileProtection: FileProtection = FakeFileProtection(),
    localId: PeerId = inboundLocalId,
    remoteId: PeerId = inboundRemoteId,
    remoteAccount: AccountId = inboundRemoteAccount,
) = FileParts(
    identity = partIdentities(localId, mapOf(remoteAccount to listOf(remoteId))),
    chunkSize = chunkSize,
    fileProtection = fileProtection,
    ports = ports,
    plaintext = plaintext,
)
