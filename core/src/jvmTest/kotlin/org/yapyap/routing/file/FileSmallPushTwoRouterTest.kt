package org.yapyap.routing.file

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.files.SystemTemporaryDirectory
import org.yapyap.crypto.e2ee.CryptoPeerLocks
import org.yapyap.crypto.e2ee.CryptoSessionConfig
import org.yapyap.crypto.e2ee.MapBackedCryptoSessionStore
import org.yapyap.crypto.e2ee.buildTestPeerIdentity
import org.yapyap.crypto.e2ee.manager.DefaultCryptoSessionManager
import org.yapyap.crypto.e2ee.session.X3dhHandshake
import org.yapyap.crypto.e2ee.testCryptoLimits
import org.yapyap.crypto.e2ee.testTransportLimits
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.crypto.signature.DefaultSignatureProvider
import org.yapyap.logging.AppLog
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.file.DefaultFileDescriptorStore
import org.yapyap.orchestrator.file.DefaultFilePlaintextSource
import org.yapyap.orchestrator.file.DefaultFileReceiveStore
import org.yapyap.orchestrator.file.DefaultFileStore
import org.yapyap.orchestrator.file.DefaultPendingFilePullStore
import org.yapyap.orchestrator.file.FileReceiveStatus
import org.yapyap.orchestrator.file.FileSource
import org.yapyap.orchestrator.file.FileUserControl
import org.yapyap.orchestrator.file.io.NioFileAccess
import org.yapyap.orchestrator.file.receive.ReceiveEngine
import org.yapyap.orchestrator.file.receive.ReceivePaths
import org.yapyap.orchestrator.runtime.file.DefaultFileTransferService
import org.yapyap.orchestrator.runtime.file.FileState
import org.yapyap.orchestrator.store.DefaultMessageRepository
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
import org.yapyap.protocol.FileId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.routing.file.port.FileIngestPort
import org.yapyap.routing.file.port.FilePlaintextSource
import org.yapyap.routing.file.port.FileReceiveEnd
import org.yapyap.routing.presence.FakePeerAvailabilityStore
import org.yapyap.routing.router.DefaultRouter
import org.yapyap.routing.router.E2eeIdentityResolverForRouter
import org.yapyap.routing.router.FakeFrontierSnapshotProvider
import org.yapyap.routing.router.FakeSyncPayloadProvider
import org.yapyap.routing.router.FileLimits
import org.yapyap.routing.router.InMemoryPacketDeduplicator
import org.yapyap.routing.router.InMemorySyncAttemptStore
import org.yapyap.routing.router.NoopCallPresence
import org.yapyap.routing.router.RefusingFilePorts
import org.yapyap.routing.router.RouterConfig
import org.yapyap.routing.router.RoutingContext
import org.yapyap.routing.router.TrackingPacketOutbox
import org.yapyap.routing.router.testTorPeers
import org.yapyap.routing.store.DefaultFileIncomingStore
import org.yapyap.routing.store.DefaultFilePullAttemptStore
import org.yapyap.routing.store.DefaultFileSealStore
import org.yapyap.routing.store.DefaultFileTransferStore
import org.yapyap.routing.store.FileSealStatus
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.FakePushGatewayCredentials
import org.yapyap.testfixtures.InMemoryOneTimePreKeyStore
import org.yapyap.testfixtures.InMemoryPeerOneTimePreKeyStore
import org.yapyap.testfixtures.PrintingAppLogger
import org.yapyap.testfixtures.RecordingFcmClient
import org.yapyap.testfixtures.RecordingWebPushClient
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.testfixtures.importHeld
import org.yapyap.transport.tor.RecordingTorTransport
import org.yapyap.transport.tor.TorIncomingEnvelope
import org.yapyap.transport.webrtc.RecordingWebRtcTransport
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

/**
 * Fast path: two routers over recording transports move a
 * small file end to end. Same wiring as [FileSmallPushLiveIntegrationTest] (real
 * protection, pusher, receive engine, GUI facade) but with a pump forwarding
 * [RecordingTorTransport] sends, so it runs in seconds in the normal suite.
 */
class FileSmallPushTwoRouterTest {

    @BeforeTest
    fun installLogger() = AppLog.init(PrintingAppLogger())

    @AfterTest
    fun resetLogger() = AppLog.reset()

    @Test
    fun twoRouters_smallFilePush_reachesReadyWithIdenticalFileId(): Unit = runBlocking {
        runPush(
            originalBytes = 96 * 1024,
            orchestratorConfig = OrchestratorConfig(
                fileCheckpointBytes = 16L * 1024L,
                fileCheckpointInterval = 200.milliseconds,
            ),
            chunkSize = 64 * 1024,
            timeout = 60.seconds,
        )
    }

    /**
     * R3.1 realistic case: a 10 MB file (above the 16-chunk window) between two real
     * routers with the default [OrchestratorConfig] reaches READY — the case that
     * deadlocked before the per-transfer actor engine.
     */
    @Test
    fun twoRouters_tenMegabytePush_reachesReadyWithDefaultConfig(): Unit = runBlocking {
        runPush(
            originalBytes = 10 * 1024 * 1024,
            orchestratorConfig = OrchestratorConfig(),
            chunkSize = 220 * 1024,
            timeout = 300.seconds,
        )
    }

    private suspend fun CoroutineScope.runPush(
        originalBytes: Int,
        orchestratorConfig: OrchestratorConfig,
        chunkSize: Int,
        timeout: Duration,
    ) {
        val crypto = DefaultCryptoProvider()
        val alicePeer = buildTestPeerIdentity(crypto, "file-local-alice")
        val bobPeer = buildTestPeerIdentity(crypto, "file-local-bob")
        val bobAccount = AccountId("bob-file-local-account")
        val aliceAccount = AccountId("alice-file-local-account")
        val clock = FakeClock(epochSeconds(10_000L))

        val aliceTor = RecordingTorTransport(TorEndpoint("alice-file-local.onion", 80))
        val bobTor = RecordingTorTransport(TorEndpoint("bob-file-local.onion", 80))
        val aliceWebRtc = RecordingWebRtcTransport()
        val bobWebRtc = RecordingWebRtcTransport()

        fun sessionManager(
            identity: E2eeIdentityResolverForRouter,
        ): DefaultCryptoSessionManager {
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
                cryptoLimits = MutableStateFlow(testCryptoLimits()),
                clock = clock,
                sessionConfig = MutableStateFlow(CryptoSessionConfig()),
                peerLocks = CryptoPeerLocks(),
            )
        }

        fun protection(
            manager: DefaultCryptoSessionManager,
            signer: DefaultSignatureProvider,
        ): EnvelopeProtections {
            val ratchet = RatchetSealer(manager)
            return EnvelopeProtections(
                hop = SignedHopProtection(signer, crypto),
                signal = RatchetWebRtcSignalProtection(ratchet),
                message = RatchetMessageProtection(ratchet),
                bootstrap = BootstrapProtection(crypto) { null },
                file = RatchetFileProtection(ratchet, crypto),
            )
        }

        val aliceIdentity = E2eeIdentityResolverForRouter(
            local = alicePeer,
            peers = mapOf(bobPeer.device.deviceId to bobPeer),
            peersByAccount = mapOf(bobAccount to listOf(bobPeer.device.deviceId)),
            torByPeer = mutableMapOf(bobPeer.device.deviceId to bobTor.advertisedEndpoint),
            crypto = crypto,
        )
        val bobIdentity = E2eeIdentityResolverForRouter(
            local = bobPeer,
            peers = mapOf(alicePeer.device.deviceId to alicePeer),
            peersByAccount = mapOf(aliceAccount to listOf(alicePeer.device.deviceId)),
            torByPeer = mutableMapOf(alicePeer.device.deviceId to aliceTor.advertisedEndpoint),
            crypto = crypto,
        )
        val aliceSigner = DefaultSignatureProvider(aliceIdentity, aliceIdentity, crypto)
        val bobSigner = DefaultSignatureProvider(bobIdentity, bobIdentity, crypto)
        val aliceProtection = protection(sessionManager(aliceIdentity), aliceSigner)
        val bobProtection = protection(sessionManager(bobIdentity), bobSigner)

        val files = NioFileAccess()
        val fileConfig = MutableStateFlow(orchestratorConfig)

        val aliceDb = openMemoryDatabase().database
        val aliceDescriptors = DefaultFileDescriptorStore(aliceDb)
        val aliceWork = Path(SystemTemporaryDirectory, "yapyap-file-local-alice-${Uuid.random()}")
        files.createDirectories(aliceWork)
        val aliceStoreDir = Path(aliceWork.toString(), "store")
        files.createDirectories(aliceStoreDir)
        val aliceFileStore = DefaultFileStore(aliceDescriptors, crypto, files, aliceStoreDir)

        val bobDb = openMemoryDatabase().database
        val bobReceives = DefaultFileReceiveStore(bobDb)
        val bobDescriptors = DefaultFileDescriptorStore(bobDb)
        val bobMessages = DefaultMessageRepository(bobDb)
        val bobPulls = DefaultPendingFilePullStore(bobDb)
        val bobWork = Path(SystemTemporaryDirectory, "yapyap-file-local-bob-${Uuid.random()}")
        files.createDirectories(bobWork)
        val bobStoreDir = Path(bobWork.toString(), "store")
        val bobIncomingDir = Path(bobWork.toString(), "incoming")
        files.createDirectories(bobStoreDir)
        files.createDirectories(bobIncomingDir)
        val bobFileStore = DefaultFileStore(bobDescriptors, crypto, files, bobStoreDir)

        val bobEngine = ReceiveEngine(
            receives = bobReceives,
            descriptors = bobDescriptors,
            pullRows = bobPulls,
            crypto = crypto,
            files = files,
            paths = ReceivePaths(bobIncomingDir),
            config = fileConfig,
            fileStore = bobFileStore,
            clock = clock,
        )

        fun buildFileRouter(
            identity: E2eeIdentityResolverForRouter,
            tor: RecordingTorTransport,
            webRtc: RecordingWebRtcTransport,
            protection: EnvelopeProtections,
            ingest: FileIngestPort,
            plaintext: FilePlaintextSource,
            db: YapYapDatabase,
        ): DefaultRouter {
            val torPeers = testTorPeers(identity, tor)
            val ctx = RoutingContext(
                localIdentity = identity,
                localDeviceId = identity.localDeviceId,
                devices = identity,
                torTransport = tor,
                webRtcTransport = webRtc,
                torPeers = torPeers,
                transportLimits = MutableStateFlow(testTransportLimits()),
                fileLimits = MutableStateFlow(FileLimits(chunkSize, chunkSize, maxSealBytes = 64 * 1024)),
                envelopeProtections = protection,
                clock = clock,
                routerConfig = MutableStateFlow(RouterConfig()),
            )
            return DefaultRouter(
                ctx = ctx,
                routes = identity,
                packetDeduplicator = InMemoryPacketDeduplicator(),
                packetOutbox = TrackingPacketOutbox(),
                peerAvailabilityStore = FakePeerAvailabilityStore(),
                syncAttemptStore = InMemorySyncAttemptStore(),
                syncPayloadProvider = FakeSyncPayloadProvider(),
                frontierSnapshotProvider = FakeFrontierSnapshotProvider(),
                spaceOffers = null,
                callPresenceSnapshotProvider = NoopCallPresence(),
                fileIngest = ingest,
                fileRequests = RefusingFilePorts(),
                filePlaintext = plaintext,
                fileSealStore = DefaultFileSealStore(db),
                fileTransferStore = DefaultFileTransferStore(db),
                fileIncomingStore = DefaultFileIncomingStore(db),
                filePullAttemptStore = DefaultFilePullAttemptStore(db),
                fcm = RecordingFcmClient(),
                webPush = RecordingWebPushClient(),
                pushGatewayCredentials = FakePushGatewayCredentials(),
            )
        }

        val aliceRouter = buildFileRouter(
            aliceIdentity, aliceTor, aliceWebRtc, aliceProtection,
            RefusingFilePorts(),
            DefaultFilePlaintextSource(aliceDescriptors, aliceFileStore, files, crypto),
            aliceDb,
        )
        val bobRouter = buildFileRouter(
            bobIdentity, bobTor, bobWebRtc, bobProtection,
            bobEngine,
            DefaultFilePlaintextSource(bobDescriptors, bobFileStore, files, crypto),
            bobDb,
        )
        // Bob only reads file state here; download, cancel and delete are not exercised.
        val bobFiles = DefaultFileTransferService(
            descriptors = bobDescriptors,
            receives = bobReceives,
            pulls = bobPulls,
            messages = DefaultMessageRepository(bobDb),
            files = files,
            changes = emptyList(),
            control = object : FileUserControl {
                override suspend fun downloadFile(fileId: FileId) = error("not used")
                override suspend fun cancelDownload(fileId: FileId) = error("not used")
                override suspend fun deleteFile(fileId: FileId) = error("not used")
            },
        )

        try {
            aliceRouter.start()
            bobRouter.start()
            // The engine's checkpoint loop is infinite: run it in its own scope and
            // cancel it on teardown, otherwise the test scope never completes.
            val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            bobEngine.start(engineScope)

            // Pump both directions until the test ends.
            val pump = launch {
                var aliceDelivered = 0
                var bobDelivered = 0
                while (true) {
                    delay(20.milliseconds)
                    val aliceSends = aliceTor.sendsExcludingHeartbeat()
                    while (aliceDelivered < aliceSends.size) {
                        val (_, env) = aliceSends[aliceDelivered++]
                        bobTor.tryEmitIncoming(TorIncomingEnvelope(aliceTor.advertisedEndpoint, env))
                    }
                    val bobSends = bobTor.sendsExcludingHeartbeat()
                    while (bobDelivered < bobSends.size) {
                        val (_, env) = bobSends[bobDelivered++]
                        aliceTor.tryEmitIncoming(TorIncomingEnvelope(bobTor.advertisedEndpoint, env))
                    }
                }
            }

            try {
                val original = ByteArray(originalBytes) { (it * 7).toByte() }
                val sourcePath = Path(aliceWork.toString(), "small.bin")
                files.openAppendWriter(sourcePath, null).use {
                    it.write(original)
                    it.flushAndSync()
                }
                val descriptor = aliceFileStore.importHeld(
                    source = FileSource.LocalPath(sourcePath),
                    fileName = "small.bin",
                    mimeType = "application/octet-stream",
                    keepCopy = true,
                )
                val fileId = descriptor.manifest.fileId

                // The harness runs no orchestrator: Bob's ingest decision (≤ autoDownloadMaxBytes)
                // creates the pull row the OFFER's admission asks for.
                bobPulls.upsertPending(fileId, clock.now())
                aliceRouter.files.pushFile(fileId, bobAccount)
                val available = withTimeout(timeout) {
                    var latest = bobFiles.fileState(fileId)
                    while (latest !is FileState.Available) {
                        delay(100.milliseconds)
                        latest = bobFiles.fileState(fileId)
                    }
                    latest
                }
                val snapshot = assertNotNull(bobReceives.find(fileId), "receive must reach READY")
                assertEquals(fileId, snapshot.manifest.fileId)
                assertEquals(FileReceiveStatus.READY, snapshot.status)
                assertEquals(descriptor.manifest.totalBytes, snapshot.manifest.totalBytes)
                assertEquals(descriptor.manifest.totalBytes, snapshot.contiguousBytes)

                // New wiring (R1.4): the router no longer collects the engine's ends flow.
                // The orchestrator's coordinator calls endIncoming on READY; the test
                // harness does it directly since it runs no coordinator.
                bobRouter.files.endIncoming(fileId, FileReceiveEnd.Ready)

                val finalPath = (available.source as FileSource.LocalPath).path
                val stored = files.openPositionedReader(finalPath).use { reader ->
                    val out = ByteArray(original.size)
                    var got = 0
                    while (got < out.size) {
                        val n = reader.readAt(got.toLong(), out, got, out.size - got)
                        check(n > 0)
                        got += n
                    }
                    out
                }
                assertContentEquals(original, stored)
                // The sender's side resolves too: bob's COMPLETE ends alice's push, with no deposit.
                val aliceSeals = DefaultFileSealStore(aliceDb)
                val aliceTransfers = DefaultFileTransferStore(aliceDb)
                withTimeout(timeout) {
                    while (aliceSeals.byFile(fileId)
                            .any { it.status != FileSealStatus.DELIVERED }
                    ) delay(50.milliseconds)
                }
                val rows = aliceSeals.byFile(fileId)
                assertTrue(rows.isNotEmpty(), "alice pushed the file")
                val allTransfers = rows.flatMap { aliceTransfers.bySeal(it.sealId) }
                // A direct push never deposits when the target stays online: only direct transfers.
                assertTrue(allTransfers.isNotEmpty())
            } finally {
                pump.cancel()
                engineScope.cancel()
            }
        } finally {
            runCatching { aliceRouter.stop() }
            runCatching { bobRouter.stop() }
            fun deleteRecursively(path: Path) {
                if (SystemFileSystem.metadataOrNull(path)?.isDirectory == true) {
                    SystemFileSystem.list(path).forEach { deleteRecursively(it) }
                }
                SystemFileSystem.delete(path, mustExist = false)
            }
            runCatching { deleteRecursively(aliceWork) }
            runCatching { deleteRecursively(bobWork) }
        }
    }
}
