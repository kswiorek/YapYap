package org.yapyap.routing.file

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.files.SystemTemporaryDirectory
import org.yapyap.crypto.e2ee.CryptoPeerLocks
import org.yapyap.crypto.e2ee.CryptoSessionConfig
import org.yapyap.crypto.e2ee.MapBackedCryptoSessionStore
import org.yapyap.crypto.e2ee.TestPeerIdentity
import org.yapyap.crypto.e2ee.buildTestPeerIdentity
import org.yapyap.crypto.e2ee.manager.DefaultCryptoSessionManager
import org.yapyap.crypto.e2ee.session.X3dhHandshake
import org.yapyap.crypto.e2ee.testCryptoLimits
import org.yapyap.crypto.e2ee.testTransportLimits
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.crypto.signature.DefaultSignatureProvider
import org.yapyap.logging.AppLog
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.dag.IngestResult
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.file.DefaultFileDescriptorStore
import org.yapyap.orchestrator.file.DefaultFilePlaintextSource
import org.yapyap.orchestrator.file.DefaultFilePullCoordinator
import org.yapyap.orchestrator.file.DefaultFileReceiveStore
import org.yapyap.orchestrator.file.DefaultFileRequestSource
import org.yapyap.orchestrator.file.DefaultFileStore
import org.yapyap.orchestrator.file.DefaultPendingFilePullStore
import org.yapyap.orchestrator.file.FileDescriptorStore
import org.yapyap.orchestrator.file.FileReceiveStatus
import org.yapyap.orchestrator.file.FileSource
import org.yapyap.orchestrator.file.io.NioFileAccess
import org.yapyap.orchestrator.file.receive.ReceiveEngine
import org.yapyap.orchestrator.file.receive.ReceivePaths
import org.yapyap.orchestrator.pipeline.InboundMessagePipeline
import org.yapyap.orchestrator.runtime.file.DefaultFileTransferService
import org.yapyap.orchestrator.store.DefaultMessageRepository
import org.yapyap.orchestrator.store.DefaultRoomRepository
import org.yapyap.orchestrator.sync.DefaultRoomVisibility
import org.yapyap.persistence.YapYapDatabase
import org.yapyap.persistence.openMemoryDatabase
import org.yapyap.protection.envelope.BootstrapProtection
import org.yapyap.protection.envelope.RatchetFileProtection
import org.yapyap.protection.envelope.RatchetMessageProtection
import org.yapyap.protection.envelope.RatchetSealer
import org.yapyap.protection.envelope.RatchetWebRtcSignalProtection
import org.yapyap.protection.envelope.SignedHopProtection
import org.yapyap.protection.service.EnvelopeProtections
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.AccountRole
import org.yapyap.protocol.FileId
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.LargeFileFrame
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PacketType
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.blockSizeFor
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.MessageAttachment
import org.yapyap.routing.file.port.FileEvent
import org.yapyap.routing.presence.FakePeerAvailabilityStore
import org.yapyap.routing.router.DefaultRouter
import org.yapyap.routing.router.E2eeIdentityResolverForRouter
import org.yapyap.routing.router.FakeFrontierSnapshotProvider
import org.yapyap.routing.router.FakeSyncPayloadProvider
import org.yapyap.routing.router.FileLimits
import org.yapyap.routing.router.InMemoryPacketDeduplicator
import org.yapyap.routing.router.InMemorySyncAttemptStore
import org.yapyap.routing.router.NoopCallPresence
import org.yapyap.routing.router.RouterConfig
import org.yapyap.routing.router.RoutingContext
import org.yapyap.routing.router.TrackingPacketOutbox
import org.yapyap.routing.router.testTorPeers
import org.yapyap.routing.store.DefaultFileIncomingStore
import org.yapyap.routing.store.DefaultFilePullAttemptStore
import org.yapyap.routing.store.DefaultFileSealStore
import org.yapyap.routing.store.DefaultFileTransferStore
import org.yapyap.routing.store.OutboxTag
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.FakeLocalIdentity
import org.yapyap.testfixtures.FakeMetadataRepository
import org.yapyap.testfixtures.FakePushGatewayCredentials
import org.yapyap.testfixtures.InMemoryOneTimePreKeyStore
import org.yapyap.testfixtures.InMemoryPeerOneTimePreKeyStore
import org.yapyap.testfixtures.PrintingAppLogger
import org.yapyap.testfixtures.RecordingFcmClient
import org.yapyap.testfixtures.RecordingWebPushClient
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.testfixtures.importHeld
import org.yapyap.transport.session.SessionPhase
import org.yapyap.transport.tor.RecordingTorTransport
import org.yapyap.transport.tor.TorIncomingEnvelope
import org.yapyap.transport.webrtc.RecordingWebRtcTransport
import org.yapyap.transport.webrtc.types.FileChannelId
import org.yapyap.transport.webrtc.types.WebRtcFileChannelEvent
import org.yapyap.transport.webrtc.types.WebRtcFileFrame
import org.yapyap.transport.webrtc.types.WebRtcSessionState
import java.util.*
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

/**
 * End-to-end: two routers move a large file over WebRTC fetch channels,
 * driven by the real receive engine, serve gate and pull coordinator. The Tor
 * mesh only carries signaling-sized traffic; no FILE packet and no FILE outbox
 * row is ever produced on either side.
 */
class FileLargePullTwoRouterTest {

    private val aliceAccount = AccountId("file-large-alice-account")
    private val bobAccount = AccountId("file-large-bob-account")
    private val roomId = RoomId(Uuid.random())
    private val fileBytesTotal = 12L * 1024L * 1024L
    private val fileName = "big.bin"
    private val mimeType = "application/octet-stream"
    private val now = epochSeconds(10_000L)

    private class FakePipeline : InboundMessagePipeline {
        private val flow = MutableSharedFlow<IngestResult>(extraBufferCapacity = 64)
        override val ingestResults = flow
        suspend fun emit(result: IngestResult) {
            flow.emit(result)
        }

        override fun start(scope: CoroutineScope) = Unit
    }

    private data class Node(
        val router: DefaultRouter,
        val coordinator: DefaultFilePullCoordinator,
        val engine: ReceiveEngine,
        val facade: DefaultFileTransferService,
        val db: YapYapDatabase,
        val receives: DefaultFileReceiveStore,
        val descriptors: FileDescriptorStore,
        val messages: DefaultMessageRepository,
        val rooms: DefaultRoomRepository,
        val pending: DefaultPendingFilePullStore,
        val fileStore: DefaultFileStore,
        val tor: RecordingTorTransport,
        val webRtc: RecordingWebRtcTransport,
        val outbox: TrackingPacketOutbox,
        val pipeline: FakePipeline,
        val clock: FakeClock,
        val work: Path,
    )

    private suspend fun buildNode(
        localPeer: TestPeerIdentity,
        peers: Map<PeerId, TestPeerIdentity>,
        peersByAccount: Map<AccountId, List<PeerId>>,
        torByPeer: MutableMap<PeerId, TorEndpoint>,
        localTor: RecordingTorTransport,
        localWebRtc: RecordingWebRtcTransport,
        clock: FakeClock,
        orchestratorConfig: OrchestratorConfig,
        routerConfig: RouterConfig,
        tag: String,
    ): Node {
        val crypto = DefaultCryptoProvider()
        val db = openMemoryDatabase().database
        val receives = DefaultFileReceiveStore(db)
        val descriptors = DefaultFileDescriptorStore(db)
        val messages = DefaultMessageRepository(db)
        val rooms = DefaultRoomRepository(db)
        val pending = DefaultPendingFilePullStore(db)
        val files = NioFileAccess()
        val work = Path(SystemTemporaryDirectory.toString(), "yapyap-file-large-$tag-${Uuid.random()}")
        files.createDirectories(work)
        val storeDir = Path(work.toString(), "store")
        val incomingDir = Path(work.toString(), "incoming")
        files.createDirectories(storeDir)
        files.createDirectories(incomingDir)
        val config = MutableStateFlow(orchestratorConfig)
        val fileStore = DefaultFileStore(descriptors, crypto, files, storeDir)
        val chunkSize = MutableStateFlow(32 * 1024)

        fun sessionManager(identity: E2eeIdentityResolverForRouter): DefaultCryptoSessionManager {
            val oneTimePreKeys = InMemoryOneTimePreKeyStore(crypto)
            return DefaultCryptoSessionManager(
                crypto = crypto,
                x3dh = X3dhHandshake(crypto),
                sessionStore = MapBackedCryptoSessionStore(oneTimePreKeys),
                oneTimePreKeys = oneTimePreKeys,
                peerOneTimePreKeys = InMemoryPeerOneTimePreKeyStore(),
                localIdentity = identity,
                localKeys = identity,
                peerKeys = identity,
                cryptoLimits = testCryptoLimits(),
                clock = clock,
                sessionConfig = MutableStateFlow(CryptoSessionConfig()),
                peerLocks = CryptoPeerLocks(),
            )
        }

        val identity = E2eeIdentityResolverForRouter(
            local = localPeer,
            peers = peers,
            peersByAccount = peersByAccount,
            torByPeer = torByPeer,
            crypto = crypto,
        )
        val signer = DefaultSignatureProvider(identity, identity, crypto)
        val ratchet = RatchetSealer(sessionManager(identity))
        val protection = EnvelopeProtections(
            hop = SignedHopProtection(signer, crypto),
            signal = RatchetWebRtcSignalProtection(ratchet),
            message = RatchetMessageProtection(ratchet),
            bootstrap = BootstrapProtection(crypto) { null },
            file = RatchetFileProtection(ratchet, crypto),
        )
        val packetOutbox = TrackingPacketOutbox()
        val engine = ReceiveEngine(
            receives = receives,
            descriptors = descriptors,
            pullRows = pending,
            crypto = crypto,
            files = files,
            paths = ReceivePaths(incomingDir),
            config = config,
            fileStore = fileStore,
            clock = clock,
        )
        val requestSource = DefaultFileRequestSource(
            messages = messages,
            visibility = DefaultRoomVisibility(messages, rooms),
            receives = receives,
            descriptors = descriptors,
            localIdentity = identity,
            coverage = engine,
            media = FakeMetadataRepository(),
            rooms = rooms,
        )
        val torPeers = testTorPeers(identity, localTor)
        val fileLimits = FileLimits(chunkSize.value, chunkSize.value, maxSealBytes = 64 * 1024)
        val ctx = RoutingContext(
            localIdentity = identity,
            localDeviceId = localPeer.device.deviceId,
            devices = identity,
            torTransport = localTor,
            webRtcTransport = localWebRtc,
            torPeers = torPeers,
            transportLimits = testTransportLimits(),
            fileLimits = fileLimits,
            envelopeProtections = protection,
            clock = clock,
            routerConfig = MutableStateFlow(routerConfig),
        )
        val router = DefaultRouter(
            ctx = ctx,
            routes = identity,
            packetDeduplicator = InMemoryPacketDeduplicator(),
            packetOutbox = packetOutbox,
            peerAvailabilityStore = FakePeerAvailabilityStore(),
            syncAttemptStore = InMemorySyncAttemptStore(),
            syncPayloadProvider = FakeSyncPayloadProvider(),
            frontierSnapshotProvider = FakeFrontierSnapshotProvider(),
            spaceOffers = null,
            readStates = null,
            callPresenceSnapshotProvider = NoopCallPresence(),
            fileIngest = engine,
            fileRequests = requestSource,
            filePlaintext = DefaultFilePlaintextSource(descriptors, fileStore, files, crypto),
            // The real stores over this node's database, not hand-written fakes.
            fileSealStore = DefaultFileSealStore(db),
            fileTransferStore = DefaultFileTransferStore(db),
            fileIncomingStore = DefaultFileIncomingStore(db),
            filePullAttemptStore = DefaultFilePullAttemptStore(db),
            fcm = RecordingFcmClient(),
            webPush = RecordingWebPushClient(),
            pushGatewayCredentials = FakePushGatewayCredentials(),
        )
        val pipeline = FakePipeline()
        val coordinator = DefaultFilePullCoordinator(
            pending = pending,
            receives = receives,
            descriptors = descriptors,
            control = engine,
            fileStore = fileStore,
            fileCarrier = router.files,
            pipeline = pipeline,
            receiveEvents = engine.receiveEvents,
            config = config,
            media = FakeMetadataRepository(),
            rooms = rooms,
            localIdentity = FakeLocalIdentity(AccountId("local")),
            mediaChanges = emptyFlow(),
            mediaMaxBytes = MutableStateFlow(Long.MAX_VALUE),
            clock = clock,
        )
        val facade = DefaultFileTransferService(
            descriptors = descriptors,
            receives = receives,
            pulls = pending,
            messages = messages,
            files = files,
            control = coordinator,
            changes = listOf(descriptors, receives, pending),
        )
        return Node(
            router, coordinator, engine, facade, db, receives, descriptors, messages, rooms, pending,
            fileStore, localTor, localWebRtc, packetOutbox, pipeline, clock, work,
        )
    }

    private inner class Mesh(
        val alice: Node,
        val bob: Node,
        val alicePeer: TestPeerIdentity,
        val bobPeer: TestPeerIdentity,
        val scope: CoroutineScope,
        val jobs: MutableList<Job>,
        val fetchFromOffsets: MutableList<Long>,
        var simulateSession: Boolean,
    ) {
        fun pumpTor(): Job = scope.launch {
            var aDelivered = 0
            var bDelivered = 0
            while (true) {
                delay(20.milliseconds)
                val aSends = alice.tor.sendsExcludingHeartbeat().toList()
                while (aDelivered < aSends.size) {
                    val (_, env) = aSends[aDelivered++]
                    bob.tor.tryEmitIncoming(TorIncomingEnvelope(alice.tor.advertisedEndpoint, env))
                }
                val bSends = bob.tor.sendsExcludingHeartbeat().toList()
                while (bDelivered < bSends.size) {
                    val (_, env) = bSends[bDelivered++]
                    alice.tor.tryEmitIncoming(TorIncomingEnvelope(bob.tor.advertisedEndpoint, env))
                }
            }
        }

        /**
         * Delivers file frames and channel closes between the two transports. Frames and closes run on
         * separate coroutines of the multi-threaded mesh scope, as the backend's separate frame and
         * event flows do, so a close can overtake frames sent before it. Frames of one channel stay in
         * order (the backend's guarantee).
         */
        fun pumpFiles(): Job = scope.launch {
            launch { forwardFrames(alice.webRtc, alicePeer.device.deviceId, bob.webRtc) }
            launch { forwardFrames(bob.webRtc, bobPeer.device.deviceId, alice.webRtc) }
            launch { forwardCloses(alice.webRtc, alicePeer.device.deviceId, bob.webRtc) }
            launch { forwardCloses(bob.webRtc, bobPeer.device.deviceId, alice.webRtc) }
        }

        suspend fun forwardFrames(
            from: RecordingWebRtcTransport,
            fromDevice: PeerId,
            to: RecordingWebRtcTransport
        ) {
            for ((channel, payload) in from.sentFileFrames) {
                val frame = LargeFileFrame.decode(payload)
                if (frame is LargeFileFrame.Pull) fetchFromOffsets += frame.fromOffset
                val incoming = WebRtcFileFrame(FileChannelId(peer = fromDevice, label = channel.label), payload)
                while (!to.tryEmitFileFrame(incoming)) delay(2.milliseconds)
            }
        }

        fun simulateSessions(): Job = scope.launch {
            val simulated = mutableSetOf<PeerId>()
            while (true) {
                delay(10.milliseconds)
                if (!simulateSession) continue
                for (peer in bob.webRtc.openSessionCalls.toList()) {
                    if (simulated.add(peer)) {
                        // The channel first, as in the real backend: CONNECTED means it is open already.
                        bob.webRtc.simulateEnvelopeChannelOpen(peer)
                        bob.webRtc.setSessionState(WebRtcSessionState(peer, SessionPhase.CONNECTED))
                    }
                }
            }
        }

        fun advanceClock(): Job = scope.launch {
            while (true) {
                delay(50.milliseconds)
                // Both nodes share one clock: advance it once per tick (twice ran it at 4x real time).
                alice.clock.advanceBy(100.milliseconds)
                if (bob.clock !== alice.clock) bob.clock.advanceBy(100.milliseconds)
            }
        }

        suspend fun start() {
            alice.router.start()
            bob.router.start()
            val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            alice.engine.start(engineScope)
            bob.engine.start(engineScope)
            jobs += engineScope.coroutineContext[Job]!!
            alice.coordinator.start(scope)
            bob.coordinator.start(scope)
            jobs += pumpTor()
            jobs += pumpFiles()
            jobs += simulateSessions()
            jobs += advanceClock()
        }

        fun stop() {
            jobs.forEach { runCatching { it.cancel() } }
        }

        suspend fun publishLargeFile(): DagPayload.Text {
            val sourceBytes = ByteArray(fileBytesTotal.toInt()) { (it * 7).toByte() }
            val sourcePath = Path(alice.work.toString(), "big.bin")
            NioFileAccess().openAppendWriter(sourcePath, null).use {
                it.write(sourceBytes)
                it.flushAndSync()
            }
            val descriptor = alice.fileStore.importHeld(
                source = FileSource.LocalPath(sourcePath),
                fileName = fileName,
                mimeType = mimeType,
                keepCopy = true,
            )
            val mid = Uuid.random()
            val payload = DagPayload.Text(
                messageId = MessageId(mid),
                roomId = roomId,
                senderAccountId = aliceAccount,
                authorDeviceId = alicePeer.device.deviceId,
                prevIds = emptyList(),
                createdAt = alice.clock.now(),
                text = "big",
                attachments = listOf(
                    MessageAttachment(descriptor.manifest.fileId, fileName, mimeType, descriptor.manifest.totalBytes)
                ),
            )
            for (node in listOf(alice, bob)) {
                for (account in listOf(aliceAccount, bobAccount)) {
                    node.db.identityQueries.putAccount(
                        account, null, false, AccountRole.MEMBER, IdentityStatus.ACTIVE, "test", false,
                    )
                }
                node.rooms.ensureRoomExists(roomId, RoomType.TEXT_CHANNEL, "r")
                node.messages.insert(
                    payload, isOrphaned = false, ancestryComplete = true,
                    verificationState = VerificationState.VERIFIED,
                )
            }
            // Holder serves the requester's account; requester resolves the holder.
            alice.rooms.upsertMember(roomId, bobAccount, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE)
            alice.rooms.upsertMember(roomId, aliceAccount, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE)
            return payload
        }

        fun torFilePackets(): List<PacketType> =
            (alice.tor.sendsExcludingHeartbeat().map { it.second } +
                    bob.tor.sendsExcludingHeartbeat().map { it.second })
                .map { it.packetType }

        /** Every tag either side ever enqueued, including rows long since delivered or removed. */
        fun outboxFileTags(): List<OutboxTag> = alice.outbox.enqueuedTags + bob.outbox.enqueuedTags

        suspend fun teardown() {
            stop()
            runCatching { alice.router.stop() }
            runCatching { bob.router.stop() }
            fun deleteRecursively(path: Path) {
                if (SystemFileSystem.metadataOrNull(path)?.isDirectory == true) {
                    SystemFileSystem.list(path).forEach { deleteRecursively(it) }
                }
                SystemFileSystem.delete(path, mustExist = false)
            }
            runCatching { deleteRecursively(alice.work) }
            runCatching { deleteRecursively(bob.work) }
        }
    }

    private suspend fun forwardCloses(
        from: RecordingWebRtcTransport,
        fromDevice: PeerId,
        to: RecordingWebRtcTransport
    ) {
        for (channel in from.closedFileChannels) {
            // Closes travel on their own path, and may overtake frames still being forwarded.
            to.tryEmitFileChannelEvent(
                WebRtcFileChannelEvent.Removed(
                    FileChannelId(
                        peer = fromDevice,
                        label = channel.label
                    )
                )
            )
        }
    }

    private suspend fun buildMesh(
        bobAutoDownload: Long = 250L * 1024L * 1024L,
        routerConfig: RouterConfig = RouterConfig(
            largeFileSessionOpenTimeout = 5.seconds,
            retryLoopMaxIdlePoll = 1.seconds,
        ),
        simulateSession: Boolean = true,
        fileConfig: OrchestratorConfig = OrchestratorConfig(
            fileCheckpointBytes = 16L * 1024L,
            fileCheckpointInterval = 200.milliseconds,
        ),
    ): Mesh {
        val crypto = DefaultCryptoProvider()
        val alicePeer = buildTestPeerIdentity(crypto, "file-large-alice")
        val bobPeer = buildTestPeerIdentity(crypto, "file-large-bob")
        val clock = FakeClock(now)
        val bobFileConfig = fileConfig.copy(autoDownloadMaxBytes = bobAutoDownload)
        val aliceTor = RecordingTorTransport(TorEndpoint("alice-large.onion", 80))
        val bobTor = RecordingTorTransport(TorEndpoint("bob-large.onion", 80))
        val aliceWebRtc = RecordingWebRtcTransport()
        val bobWebRtc = RecordingWebRtcTransport()
        val alice = buildNode(
            localPeer = alicePeer,
            peers = mapOf(bobPeer.device.deviceId to bobPeer),
            peersByAccount = mapOf(bobAccount to listOf(bobPeer.device.deviceId)),
            torByPeer = mutableMapOf(bobPeer.device.deviceId to bobTor.advertisedEndpoint),
            localTor = aliceTor, localWebRtc = aliceWebRtc, clock = clock,
            orchestratorConfig = fileConfig, routerConfig = routerConfig, tag = "alice",
        )
        val bob = buildNode(
            localPeer = bobPeer,
            peers = mapOf(alicePeer.device.deviceId to alicePeer),
            peersByAccount = mapOf(aliceAccount to listOf(alicePeer.device.deviceId)),
            torByPeer = mutableMapOf(alicePeer.device.deviceId to aliceTor.advertisedEndpoint),
            localTor = bobTor, localWebRtc = bobWebRtc, clock = clock,
            orchestratorConfig = bobFileConfig, routerConfig = routerConfig, tag = "bob",
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val mesh = Mesh(
            alice, bob, alicePeer, bobPeer, scope, mutableListOf(), Collections.synchronizedList(mutableListOf()),
            simulateSession = simulateSession,
        )
        return mesh
    }

    private suspend fun readFinal(node: Node, fileId: FileId, size: Int): ByteArray {
        val path = Path(node.work.toString(), "store", fileId.value)
        return NioFileAccess().openPositionedReader(path).use { reader ->
            val out = ByteArray(size)
            var got = 0
            while (got < out.size) {
                val n = reader.readAt(got.toLong(), out, got, out.size - got)
                check(n > 0)
                got += n
            }
            out
        }
    }

    @BeforeTest
    fun installLogger() = AppLog.init(PrintingAppLogger())

    @AfterTest
    fun resetLogger() = AppLog.reset()

    @Test
    fun autoDownload_endToEnd_largeFileReachesReady() = runBlocking {
        val mesh = buildMesh()
        try {
            mesh.start()
            val payload = mesh.publishLargeFile()
            val fileId = payload.attachments.single().fileId
            mesh.bob.pipeline.emit(IngestResult.Inserted(payload))
            try {
                withTimeout(90.seconds) {
                    while (mesh.bob.receives.find(fileId)?.status != FileReceiveStatus.READY) delay(100.milliseconds)
                }
            } catch (e: TimeoutCancellationException) {
                val row = mesh.bob.receives.find(fileId)
                throw AssertionError(
                    "fetch did not complete: status=${row?.status} P=${row?.contiguousBytes} " +
                            "mismatches=${row?.hashMismatches} staged=${mesh.bob.receives.stagedRefsByFile(fileId).size} " +
                            "fetchOffsets=${mesh.fetchFromOffsets}",
                    e,
                )
            }
            val stored = readFinal(mesh.bob, fileId, fileBytesTotal.toInt())
            val original = ByteArray(fileBytesTotal.toInt()) { (it * 7).toByte() }
            assertContentEquals(original, stored)
            // The large path never touches Tor payloads or the outbox.
            assertTrue(mesh.torFilePackets().none { it == PacketType.FILE }, "no FILE packet crossed Tor")
            assertTrue(
                mesh.outboxFileTags()
                    .none { it.kind in OutboxTag.Kind.FILE_KINDS || it.kind == OutboxTag.Kind.FILE_REQUEST },
                "no FILE outbox rows on either side",
            )
        } finally {
            mesh.stop()
            runCatching { mesh.alice.router.stop() }
            runCatching { mesh.bob.router.stop() }
            fun deleteRecursively(path: Path) {
                if (SystemFileSystem.metadataOrNull(path)?.isDirectory == true) {
                    SystemFileSystem.list(path).forEach { deleteRecursively(it) }
                }
                SystemFileSystem.delete(path, mustExist = false)
            }
            runCatching { deleteRecursively(mesh.alice.work) }
            runCatching { deleteRecursively(mesh.bob.work) }
        }
    }

    @Test
    fun aboveLimit_gatedUntilAccepted() = runBlocking {
        val mesh = buildMesh(bobAutoDownload = 11L * 1024L * 1024L)
        try {
            mesh.start()
            val payload = mesh.publishLargeFile()
            val fileId = payload.attachments.single().fileId
            mesh.bob.pipeline.emit(IngestResult.Inserted(payload))
            delay(3000.milliseconds)
            // Gated: nothing is stored and no request or fetch starts before the click.
            assertNull(mesh.bob.receives.find(fileId), "above the limit nothing is stored")
            assertNull(mesh.bob.pending.find(fileId))
            assertTrue(mesh.bob.webRtc.openSessionCalls.isEmpty())
            assertTrue(mesh.fetchFromOffsets.isEmpty())
            assertTrue(mesh.alice.webRtc.sendFileFrameCalls.isEmpty())
            // Download re-opens the pull and the fetch completes end to end.
            mesh.bob.facade.downloadFile(fileId)
            withTimeout(90.seconds) {
                while (mesh.bob.receives.find(fileId)?.status != FileReceiveStatus.READY) delay(100.milliseconds)
            }
            val stored = readFinal(mesh.bob, fileId, fileBytesTotal.toInt())
            assertContentEquals(ByteArray(fileBytesTotal.toInt()) { (it * 7).toByte() }, stored)
            assertNull(mesh.bob.pending.find(fileId))
        } finally {
            mesh.teardown()
        }
    }

    @Test
    fun sessionDrop_midFile_resumesFromCheckpoint() = runBlocking {
        val mesh = buildMesh()
        try {
            mesh.start()
            val payload = mesh.publishLargeFile()
            val fileId = payload.attachments.single().fileId
            mesh.bob.pipeline.emit(IngestResult.Inserted(payload))
            // Drop the channel mid-fetch (after progress, long before done).
            withTimeout(30.seconds) {
                while ((mesh.bob.receives.find(fileId)?.contiguousBytes ?: 0L) < 65_536L) delay(50.milliseconds)
            }
            if (mesh.bob.receives.find(fileId)?.status == FileReceiveStatus.READY) {
                // Fetch outran the drop window: still a valid end-to-end pass.
                val stored = readFinal(mesh.bob, fileId, fileBytesTotal.toInt())
                assertContentEquals(ByteArray(fileBytesTotal.toInt()) { (it * 7).toByte() }, stored)
                return@runBlocking
            }
            val channel = mesh.bob.webRtc.openedChannels.single()
            mesh.bob.webRtc.closeFileChannel(channel)
            // A fresh fetch names the checkpointed P as its offset.
            withTimeout(90.seconds) {
                while (mesh.fetchFromOffsets.size < 2) delay(100.milliseconds)
            }
            assertTrue(mesh.fetchFromOffsets[1] > 0, "resume starts at P, got ${mesh.fetchFromOffsets}")
            withTimeout(90.seconds) {
                while (mesh.bob.receives.find(fileId)?.status != FileReceiveStatus.READY) delay(100.milliseconds)
            }
            val stored = readFinal(mesh.bob, fileId, fileBytesTotal.toInt())
            assertContentEquals(ByteArray(fileBytesTotal.toInt()) { (it * 7).toByte() }, stored)
        } finally {
            mesh.teardown()
        }
    }

    @Test
    fun allHoldersOffline_pendingThenFetchedWhenOnline() = runBlocking {
        val mesh = buildMesh()
        val aliceEndpoint = mesh.alice.tor.advertisedEndpoint
        mesh.bob.tor.unlinkedEndpoints.add(aliceEndpoint)
        try {
            mesh.start()
            val payload = mesh.publishLargeFile()
            val fileId = payload.attachments.single().fileId
            mesh.bob.pipeline.emit(IngestResult.Inserted(payload))
            delay(2000.milliseconds)
            // Nobody to ask: PENDING, no session, no fetch.
            assertNotNull(mesh.bob.pending.find(fileId))
            assertTrue(mesh.bob.webRtc.openSessionCalls.isEmpty(), "unreachable candidate is not asked")
            assertTrue(mesh.fetchFromOffsets.isEmpty())
            // The holder comes online: the pending request fires and completes.
            mesh.bob.tor.unlinkedEndpoints.remove(aliceEndpoint)
            mesh.bob.tor.setSessionState(aliceEndpoint, SessionPhase.CONNECTED)
            withTimeout(90.seconds) {
                while (mesh.bob.receives.find(fileId)?.status != FileReceiveStatus.READY) delay(100.milliseconds)
            }
            val stored = readFinal(mesh.bob, fileId, fileBytesTotal.toInt())
            assertContentEquals(ByteArray(fileBytesTotal.toInt()) { (it * 7).toByte() }, stored)
        } finally {
            mesh.teardown()
        }
    }

    @Test
    fun holderOnline_noSession_reportsNoDirectConnection() = runBlocking {
        val mesh = buildMesh(simulateSession = false)
        try {
            mesh.start()
            val payload = mesh.publishLargeFile()
            mesh.bob.pipeline.emit(IngestResult.Inserted(payload))
            val seen = mutableListOf<FileEvent>()
            val collect = launch { mesh.bob.router.files.fileEvents.collect { seen += it } }
            withTimeout(20.seconds) {
                while (seen.none { it is FileEvent.NoDirectConnection }) delay(100.milliseconds)
            }
            collect.cancel()
            // Online-but-unconnectable is never a decline and never falls back to Tor.
            val fileId = payload.attachments.single().fileId
            assertNotNull(mesh.bob.pending.find(fileId), "request stays pending")
            assertTrue(mesh.bob.webRtc.openSessionCalls.isNotEmpty(), "sessions were attempted")
            assertTrue(mesh.fetchFromOffsets.isEmpty(), "no fetch without a session")
            assertTrue(mesh.torFilePackets().none { it == PacketType.FILE }, "nothing falls back to Tor")
        } finally {
            mesh.teardown()
        }
    }

    @Test
    fun largeFetch_64MB_defaultCheckpointAndWindow() = runBlocking {
        // Default checkpoint (8 MiB) and window (32 MiB): bounded memory with production cadence.
        // Frames stay small so the 64 MB transfer fits the test budget. Router polling stays fast.
        val defaultMesh = buildMesh(
            routerConfig = RouterConfig(largeFileSessionOpenTimeout = 5.seconds, retryLoopMaxIdlePoll = 1.seconds),
            fileConfig = OrchestratorConfig(),
        )
        try {
            defaultMesh.start()
            val size = 64L * 1024L * 1024L
            val sourceBytes = ByteArray(size.toInt()) { (it * 7).toByte() }
            val sourcePath = Path(defaultMesh.alice.work.toString(), "big64.bin")
            NioFileAccess().openAppendWriter(sourcePath, null).use {
                it.write(sourceBytes)
                it.flushAndSync()
            }
            val descriptor = defaultMesh.alice.fileStore.importHeld(
                source = FileSource.LocalPath(sourcePath),
                fileName = fileName,
                mimeType = mimeType,
                keepCopy = true,
            )
            val mid = Uuid.random()
            val payload = DagPayload.Text(
                messageId = MessageId(mid),
                roomId = roomId,
                senderAccountId = aliceAccount,
                authorDeviceId = defaultMesh.alicePeer.device.deviceId,
                prevIds = emptyList(),
                createdAt = defaultMesh.alice.clock.now(),
                text = "big64",
                attachments = listOf(
                    MessageAttachment(descriptor.manifest.fileId, fileName, mimeType, descriptor.manifest.totalBytes)
                ),
            )
            for (node in listOf(defaultMesh.alice, defaultMesh.bob)) {
                for (account in listOf(aliceAccount, bobAccount)) {
                    node.db.identityQueries.putAccount(
                        account, null, false, AccountRole.MEMBER, IdentityStatus.ACTIVE, "test", false,
                    )
                }
                node.rooms.ensureRoomExists(roomId, RoomType.TEXT_CHANNEL, "r")
                node.messages.insert(
                    payload, isOrphaned = false, ancestryComplete = true,
                    verificationState = VerificationState.VERIFIED,
                )
            }
            defaultMesh.alice.rooms.upsertMember(roomId, bobAccount, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE)
            defaultMesh.alice.rooms.upsertMember(roomId, aliceAccount, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE)
            defaultMesh.bob.pipeline.emit(IngestResult.Inserted(payload))
            try {
                withTimeout(120.seconds) {
                    while (defaultMesh.bob.receives.find(descriptor.manifest.fileId)?.status != FileReceiveStatus.READY) delay(
                        200
                    )
                }
            } catch (e: TimeoutCancellationException) {
                val row = defaultMesh.bob.receives.find(descriptor.manifest.fileId)
                throw AssertionError(
                    "64 MB fetch did not complete: status=${row?.status} P=${row?.contiguousBytes} " +
                            "staged=${defaultMesh.bob.receives.stagedRefsByFile(descriptor.manifest.fileId).size}"
                )
            }
            val stored = readFinal(defaultMesh.bob, descriptor.manifest.fileId, size.toInt())
            assertContentEquals(sourceBytes, stored)
            // The large path never touches Tor payloads or the outbox.
            assertTrue(defaultMesh.torFilePackets().none { it == PacketType.FILE })
            assertTrue(
                defaultMesh.outboxFileTags()
                    .none { it.kind in OutboxTag.Kind.FILE_KINDS || it.kind == OutboxTag.Kind.FILE_REQUEST }
            )
        } finally {
            defaultMesh.teardown()
        }
    }

    @Test
    fun mismatchAtSource_abortsAndRetries() = runBlocking {
        val mesh = buildMesh()
        try {
            mesh.start()
            val payload = mesh.publishLargeFile()
            val fileId = payload.attachments.single().fileId
            // Corrupt the holder's stored copy in its second block: every serve ABORTs there.
            // The holder's two-pass check catches it before any bad byte goes out, so the
            // receiver never records a mismatch — it re-asks the same holder (MISMATCH retries
            // same first) and the holder ABORTs again.
            val holderPath = Path(mesh.alice.work.toString(), "store", fileId.value)
            val stored = readFinal(mesh.alice, fileId, fileBytesTotal.toInt())
            val blockSize = blockSizeFor(fileBytesTotal)
            val corruptAt = blockSize + 10
            stored[corruptAt] = (stored[corruptAt] + 1).toByte()
            NioFileAccess().openAppendWriter(holderPath, 0).use {
                it.write(stored)
                it.flushAndSync()
            }
            mesh.bob.pipeline.emit(IngestResult.Inserted(payload))
            // The fetch is retried from the checkpointed prefix; it never reaches READY.
            withTimeout(60.seconds) {
                while (mesh.fetchFromOffsets.size < 2) delay(200.milliseconds)
            }
            val row = mesh.bob.receives.find(fileId)
            assertTrue(row?.status != FileReceiveStatus.READY, "corrupt source must not complete")
            assertTrue(mesh.fetchFromOffsets.size >= 2, "re-requested after ABORT, got ${mesh.fetchFromOffsets}")
        } finally {
            mesh.teardown()
        }
    }

    @Test
    fun twoConcurrentFetches_fromOnePeer() = runBlocking {
        val mesh = buildMesh()
        try {
            mesh.start()
            // Two files from the same holder: both stream at once on their own channels.
            val payloadA = mesh.publishLargeFile()
            val fileA = payloadA.attachments.single().fileId
            val bytesB = ByteArray(fileBytesTotal.toInt()) { (it * 3 + 1).toByte() }
            val srcB = Path(mesh.alice.work.toString(), "big-b.bin")
            NioFileAccess().openAppendWriter(srcB, null).use { it.write(bytesB); it.flushAndSync() }
            val descB = mesh.alice.fileStore.importHeld(
                FileSource.LocalPath(srcB), "b.bin", mimeType, keepCopy = true,
            )
            val payloadB = DagPayload.Text(
                messageId = MessageId(Uuid.random()),
                roomId = roomId,
                senderAccountId = aliceAccount,
                authorDeviceId = mesh.alicePeer.device.deviceId,
                prevIds = emptyList(),
                createdAt = mesh.alice.clock.now(),
                text = "big-b",
                attachments = listOf(
                    MessageAttachment(
                        descB.manifest.fileId,
                        "b.bin",
                        mimeType,
                        descB.manifest.totalBytes
                    )
                ),
            )
            for (node in listOf(mesh.alice, mesh.bob)) {
                node.messages.insert(
                    payloadB, isOrphaned = false, ancestryComplete = true,
                    verificationState = VerificationState.VERIFIED,
                )
            }
            mesh.bob.pipeline.emit(IngestResult.Inserted(payloadA))
            mesh.bob.pipeline.emit(IngestResult.Inserted(payloadB))
            withTimeout(120.seconds) {
                while (mesh.bob.receives.find(fileA)?.status != FileReceiveStatus.READY ||
                    mesh.bob.receives.find(descB.manifest.fileId)?.status != FileReceiveStatus.READY
                ) delay(200.milliseconds)
            }
            assertContentEquals(
                ByteArray(fileBytesTotal.toInt()) { (it * 7).toByte() },
                readFinal(mesh.bob, fileA, fileBytesTotal.toInt()),
            )
            assertContentEquals(bytesB, readFinal(mesh.bob, descB.manifest.fileId, fileBytesTotal.toInt()))
        } finally {
            mesh.teardown()
        }
    }
}
