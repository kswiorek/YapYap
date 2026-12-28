package org.yapyap.routing.file

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import org.yapyap.crypto.e2ee.buildTestPeerIdentity
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.logging.AppLog
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.file.FileReceiveStatus
import org.yapyap.orchestrator.runtime.file.FileState
import org.yapyap.protocol.AccountId
import org.yapyap.routing.file.port.FileReceiveEnd
import org.yapyap.routing.presence.FakePeerAvailabilityStore
import org.yapyap.routing.router.LocalTransportStatus
import org.yapyap.routing.router.FakeSyncPayloadProvider
import org.yapyap.routing.router.assembleRouter
import org.yapyap.routing.router.ratchetProtections
import org.yapyap.routing.router.testRoutingContext
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.testfixtures.NoopMediaTracks
import org.yapyap.testfixtures.PrintingAppLogger
import org.yapyap.testfixtures.TempDirs
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.testfixtures.testWebRtcEngine
import org.yapyap.transport.tor.backend.KmpTorBackend
import org.yapyap.transport.tor.backend.TorBackendConfig
import org.yapyap.transport.tor.transport.DefaultTorTransport
import org.yapyap.transport.tor.transport.TorTransport
import org.yapyap.transport.webrtc.backend.DefaultWebRtcBackend
import org.yapyap.transport.webrtc.backend.WebRtcBackendConfig
import org.yapyap.transport.webrtc.transport.DefaultWebRtcTransport
import org.yapyap.transport.webrtc.transport.WebRtcTransport
import org.yapyap.testfixtures.NoOfferedIceServers
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Live path: two live-Tor routers move a small file end to end.
 * Alice imports via the real [org.yapyap.orchestrator.file.FileStore], pushes through
 * her router's [org.yapyap.routing.router.Router.files]; Bob's receive engine
 * stages, checkpoints and completes; the GUI-facing
 * [org.yapyap.orchestrator.runtime.file.FileTransferService] reports READY with the
 * identical fileId and the stored bytes match.
 *
 * Opt-in: `./gradlew :core:jvmTest -PintegrationTests=true`
 */
class FileSmallPushLiveIntegrationTest {

    private val tempDirs = TempDirs()
    private val crypto = DefaultCryptoProvider()

    @BeforeTest
    fun installLogger() = AppLog.init(PrintingAppLogger())

    @AfterTest
    fun cleanUp() {
        AppLog.reset()
        tempDirs.deleteAll()
    }

    @Test
    fun twoRouters_liveTor_smallFilePush_reachesReadyWithIdenticalFileId() = runBlocking {
        val clock = FakeClock(epochSeconds(10_000L))
        val aliceMember = FileMember(
            AccountId("alice-file-live-account"),
            buildTestPeerIdentity(crypto, "file-live-alice"),
            endpoint = null,
        )
        val bobMember = FileMember(
            AccountId("bob-file-live-account"),
            buildTestPeerIdentity(crypto, "file-live-bob"),
            endpoint = null,
        )
        val alice = liveNode(aliceMember, bobMember, clock)
        val bob = liveNode(bobMember, aliceMember, clock)
        try {
            bob.router.start()
            alice.router.start()
            withTimeout(5.minutes) {
                alice.router.presence.localTransportStatus.first { it == LocalTransportStatus.Online }
                bob.router.presence.localTransportStatus.first { it == LocalTransportStatus.Online }
            }
            val bobDevice = bobMember.peer.device.deviceId
            val aliceDevice = aliceMember.peer.device.deviceId
            alice.identity.setTorEndpoint(bobDevice, bob.identity.resolveTorEndpointForDevice(bobDevice))
            bob.identity.setTorEndpoint(aliceDevice, alice.identity.resolveTorEndpointForDevice(aliceDevice))
            // Give LinkKeeper a chance to open sessions before the first push: with a frozen FakeClock a parked first
            // attempt would never become due again.
            delay(3.seconds)

            val original = meshBytes(96 * 1024)
            val descriptor = alice.files.import(original, "small.bin")
            val fileId = descriptor.manifest.fileId
            // The harness runs no orchestrator: Bob's ingest creates the pull row admission asks for.
            bob.files.world.stores.pendingFilePulls.upsertPending(fileId, clock.now())

            alice.router.files.pushFile(fileId, bobMember.account)

            val transfers = bob.files.transfers()
            withTimeout(240.seconds) {
                while (transfers.fileState(fileId) !is FileState.Available) {
                    delay(1.seconds)
                    // Keep the frozen FakeClock moving so parked outbox rows become due and retry once the Tor links
                    // are open.
                    clock.advanceBy(5.seconds)
                }
            }
            val received = assertNotNull(bob.files.world.stores.fileReceives.find(fileId), "receive must reach READY")
            assertEquals(fileId, received.manifest.fileId)
            assertEquals(FileReceiveStatus.READY, received.status)
            assertEquals(descriptor.manifest.totalBytes, received.manifest.totalBytes)
            assertEquals(descriptor.manifest.totalBytes, received.contiguousBytes)
            assertIs<FileState.Available>(transfers.fileState(fileId))
            assertContentEquals(original, bob.files.stored(fileId))

            // No coordinator here: answer the authors directly.
            bob.router.files.endIncoming(fileId, FileReceiveEnd.Ready)
        } finally {
            alice.close()
            bob.close()
        }
    }

    /** A router over the real Tor and WebRTC transports, on the files of a [FileDevice]. */
    private inner class LiveNode(
        val identity: FakeIdentities,
        val files: FileDevice,
        clock: FakeClock,
    ) {
        private val rtcEngine = testWebRtcEngine()
        private val tor: TorTransport = DefaultTorTransport(
            KmpTorBackend(
                torStateRootPath = tempDirs.create("yapyap-file-tor"),
                config = MutableStateFlow(TorBackendConfig(startupTimeout = 180.seconds)),
            ),
        )
        private val webRtc: WebRtcTransport = DefaultWebRtcTransport(
            DefaultWebRtcBackend(
                MutableStateFlow(WebRtcBackendConfig()),
                rtcEngine,
                networkMonitor = null,
                mediaTracks = NoopMediaTracks,
                iceServerSource = NoOfferedIceServers,
            ),
        )
        val router = assembleRouter(
            ctx = testRoutingContext(
                identity, tor, webRtc, clock,
                protections = ratchetProtections(identity, clock, crypto),
                fileChunkSize = CHUNK_BYTES,
            ),
            routes = identity,
            dedup = files.world.stores.deduplicator,
            outbox = files.world.stores.outbox,
            availability = FakePeerAvailabilityStore(),
            syncAttempts = files.world.stores.syncAttempts,
            syncPayloads = FakeSyncPayloadProvider(),
            files = files.ports,
            requests = files.ports,
            plaintext = files.world.plaintext,
            seals = files.world.stores.fileSeals,
            transfers = files.world.stores.fileTransfers,
            incoming = files.world.stores.fileIncoming,
            pullAttempts = files.world.stores.filePullAttempts,
        )

        suspend fun close() {
            router.stop()
            rtcEngine.close()
            files.close()
        }
    }

    private suspend fun liveNode(self: FileMember, other: FileMember, clock: FakeClock): LiveNode {
        val files = FileDevice.start(self.account, clock)
        files.world.config.value = OrchestratorConfig(
            fileCheckpointBytes = 16L * 1024,
            fileCheckpointInterval = 200.milliseconds,
        )
        return LiveNode(fileIdentities(self, listOf(other), crypto), files, clock)
    }

    private companion object {
        const val CHUNK_BYTES = 64 * 1024
    }
}
