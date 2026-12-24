package org.yapyap.routing.router


import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.files.SystemTemporaryDirectory
import org.yapyap.crypto.e2ee.testTransportLimits
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.logging.AppLog
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.call.RecordingCallMedia
import org.yapyap.orchestrator.fold.room.RoomStateChange
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.call.DefaultCallService
import org.yapyap.orchestrator.runtime.call.LocalCallState
import org.yapyap.orchestrator.space.SpaceViewReader
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.identity.DeviceIdentity
import org.yapyap.protocol.identity.EncryptionPublicKey
import org.yapyap.protocol.identity.SigningPublicKey
import org.yapyap.routing.call.port.CallPresenceSnapshotProvider
import org.yapyap.routing.presence.FakePeerAvailabilityStore
import org.yapyap.routing.router.Audience
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.FakeLocalIdentity
import org.yapyap.testfixtures.FakePushGatewayCredentials
import org.yapyap.testfixtures.FakeRoomRepository
import org.yapyap.testfixtures.FakeSpaceRepository
import org.yapyap.testfixtures.NoOfferedIceServers
import org.yapyap.testfixtures.NoopMediaTracks
import org.yapyap.testfixtures.NoopRoomEventProjector
import org.yapyap.testfixtures.PrintingAppLogger
import org.yapyap.testfixtures.RecordingFcmClient
import org.yapyap.testfixtures.RecordingWebPushClient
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
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

/**
 * Two [org.yapyap.routing.router.DefaultRouter] instances over real [DefaultTorTransport]/[KmpTorBackend] and real WebRTC stacks.
 * Verifies a text message from Alice → Bob over **Tor** through the full router encode/decode path.
 *
 * Opt-in: `./gradlew :core:jvmTest -PintegrationTests=true`
 */
class DefaultRouterLiveIntegrationTest {

    @BeforeTest
    fun installLogger() = AppLog.init(PrintingAppLogger())

    @AfterTest
    fun resetLogger() = AppLog.reset()

    private val alicePeer =
        PeerId("routeraliceaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
    private val bobPeer =
        PeerId("routerbobbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")

    private fun localDevice(peer: PeerId): DeviceIdentity =
        DeviceIdentity(
            deviceId = peer,
            signingKey = SigningPublicKey(byteArrayOf(1)),
            encryptionKey = EncryptionPublicKey(byteArrayOf(2)),
        )

    private fun sampleText(): DagPayload.Text =
        DagPayload.Text(
            messageId = MessageId(Uuid.random()),
            roomId = RoomId(Uuid.random()),
            senderAccountId = AccountId("alice-acct"),
            prevIds = emptyList(),
            createdAt = epochSeconds(0L),
            text = "hello-live-router",
            authorDeviceId = alicePeer,
        )

    @Test
    fun twoRouters_torTransport_deliversTextMessageEndToEnd() = runBlocking {
        val bobAccount = AccountId("bob-live-account")

        val aliceTorDir = Path(SystemTemporaryDirectory, "yapyap-router-alice-tor-${Uuid.random()}")
        val bobTorDir = Path(SystemTemporaryDirectory, "yapyap-router-bob-tor-${Uuid.random()}")
        SystemFileSystem.createDirectories(aliceTorDir)
        SystemFileSystem.createDirectories(bobTorDir)
        val torConfig = MutableStateFlow(TorBackendConfig(startupTimeout = 180.seconds))
        val webRtcConfig = MutableStateFlow(WebRtcBackendConfig())

        val aliceTorBackend =
            KmpTorBackend(
                torStateRootPath = aliceTorDir,
                config = torConfig,
            )
        val bobTorBackend =
            KmpTorBackend(
                torStateRootPath = bobTorDir,
                config = torConfig,
            )

        val aliceTorTransport = DefaultTorTransport(aliceTorBackend)
        val bobTorTransport = DefaultTorTransport(bobTorBackend)
        val aliceEngine = testWebRtcEngine()
        val aliceWebRtc =
            DefaultWebRtcTransport(
                DefaultWebRtcBackend(
                    webRtcConfig,
                    aliceEngine,
                    networkMonitor = null,
                    mediaTracks = NoopMediaTracks,
                    iceServerSource = NoOfferedIceServers
                )
            )
        val bobEngine = testWebRtcEngine()
        val bobWebRtc =
            DefaultWebRtcTransport(
                DefaultWebRtcBackend(
                    webRtcConfig,
                    bobEngine,
                    networkMonitor = null,
                    mediaTracks = NoopMediaTracks,
                    iceServerSource = NoOfferedIceServers
                )
            )

        val aliceTorMap = mutableMapOf<PeerId, TorEndpoint>()
        val bobTorMap = mutableMapOf<PeerId, TorEndpoint>()

        val aliceIdentity =
            FakeIdentityResolverForRouter(
                localDevice = localDevice(alicePeer),
                peersByAccount = mapOf(bobAccount to listOf(bobPeer)),
                torByPeer = aliceTorMap,
            )
        val bobIdentity =
            FakeIdentityResolverForRouter(
                localDevice = localDevice(bobPeer),
                // Bob must know Alice's device: the Sprint 4 unknown-device policy drops
                // non-BOOTSTRAP packets from devices with no row, so without this entry
                // her MESSAGE would be silently skipped and the test would time out.
                peersByAccount = mapOf(AccountId("alice-acct") to listOf(alicePeer)),
                torByPeer = bobTorMap,
            )

        val clock = FakeClock(epochSeconds(10_000L))
        val aliceRouter = buildRouter(aliceIdentity, aliceTorTransport, aliceWebRtc, clock, NoopCallPresence())
        val bobRouter = buildRouter(bobIdentity, bobTorTransport, bobWebRtc, clock, NoopCallPresence())

        try {
            bobRouter.start()
            aliceRouter.start()
            // start() no longer waits for bootstrap. Dialing Bob before his
            // descriptor is uploaded makes Alice's Tor cache the miss, and with
            // the FakeClock the outbox never retries — wait until both onions
            // are actually dialable, as a real peer would be.
            withTimeout(5.minutes) {
                aliceRouter.presence.localTransportStatus.first { it == LocalTransportStatus.Online }
                bobRouter.presence.localTransportStatus.first { it == LocalTransportStatus.Online }
            }

            aliceTorMap[bobPeer] = bobIdentity.resolveTorEndpointForDevice(bobPeer)!!
            bobTorMap[alicePeer] = aliceIdentity.resolveTorEndpointForDevice(alicePeer)!!
            // The Tor link keeper already tried each peer when Tor became Ready — before the
            // endpoints above were known — and backed off on the FakeClock, which never
            // advances, so it would never retry and the message would park with "No open
            // link". Announcing clears that backoff and opens the links now, as the app does
            // once it learns its peers' endpoints.
            aliceRouter.presence.announceOnline()
            bobRouter.presence.announceOnline()

            val outbound = sampleText()

            val inbound =
                withTimeout(420_000L.milliseconds) {
                    coroutineScope {
                        val waitMsg =
                            async {
                                bobRouter.messages.incomingMessages.first()
                            }
                        delay(300L.milliseconds)
                        aliceRouter.messages.sendMessage(bobAccount, outbound, Audience.USERS)
                        waitMsg.await()
                    }
                }

            val text = assertIs<DagPayload.Text>(inbound)
            assertEquals(outbound.messageId, text.messageId)
            assertEquals(outbound.text, text.text)
            assertEquals(outbound.roomId, text.roomId)
        } finally {
            runCatching { aliceRouter.stop() }
            runCatching { bobRouter.stop() }
            aliceEngine.close()
            bobEngine.close()
            runCatching { deleteRecursively(aliceTorDir) }
            runCatching { deleteRecursively(bobTorDir) }
        }
    }

    @Test
    fun twoRouters_callPresence_joinIsSeenAndLeaveClearsIt() = runBlocking<Unit> {
        val aliceAccount = AccountId("alice-acct")
        val bobAccount = AccountId("bob-live-account")
        val room = RoomId(Uuid.random())

        val aliceTorDir = Path(SystemTemporaryDirectory, "yapyap-router-call-alice-tor-${Uuid.random()}")
        val bobTorDir = Path(SystemTemporaryDirectory, "yapyap-router-call-bob-tor-${Uuid.random()}")
        SystemFileSystem.createDirectories(aliceTorDir)
        SystemFileSystem.createDirectories(bobTorDir)
        val torConfig = MutableStateFlow(TorBackendConfig(startupTimeout = 180.seconds))
        val webRtcConfig = MutableStateFlow(WebRtcBackendConfig())

        val aliceTorTransport = DefaultTorTransport(KmpTorBackend(torStateRootPath = aliceTorDir, config = torConfig))
        val bobTorTransport = DefaultTorTransport(KmpTorBackend(torStateRootPath = bobTorDir, config = torConfig))
        val aliceEngine = testWebRtcEngine()
        val aliceWebRtc =
            DefaultWebRtcTransport(
                DefaultWebRtcBackend(
                    webRtcConfig,
                    aliceEngine,
                    networkMonitor = null,
                    mediaTracks = NoopMediaTracks,
                    iceServerSource = NoOfferedIceServers
                )
            )
        val bobEngine = testWebRtcEngine()
        val bobWebRtc =
            DefaultWebRtcTransport(
                DefaultWebRtcBackend(
                    webRtcConfig,
                    bobEngine,
                    networkMonitor = null,
                    mediaTracks = NoopMediaTracks,
                    iceServerSource = NoOfferedIceServers
                )
            )

        val aliceTorMap = mutableMapOf<PeerId, TorEndpoint>()
        val bobTorMap = mutableMapOf<PeerId, TorEndpoint>()

        val aliceIdentity =
            FakeIdentityResolverForRouter(
                localDevice = localDevice(alicePeer),
                peersByAccount = mapOf(bobAccount to listOf(bobPeer)),
                torByPeer = aliceTorMap,
                localAccount = aliceAccount,
            )
        val bobIdentity =
            FakeIdentityResolverForRouter(
                localDevice = localDevice(bobPeer),
                peersByAccount = mapOf(aliceAccount to listOf(alicePeer)),
                torByPeer = bobTorMap,
                localAccount = bobAccount,
            )

        // Real transports run in real time, so presence expiry and ringing use the wall clock.
        val clock = Clock.System
        val aliceConfig = MutableStateFlow(OrchestratorConfig())
        val bobConfig = MutableStateFlow(OrchestratorConfig())
        val aliceLocalCall = LocalCallState(callRoomRepository(room, aliceAccount, bobAccount), clock, aliceConfig)
        val bobLocalCall = LocalCallState(callRoomRepository(room, aliceAccount, bobAccount), clock, bobConfig)

        val aliceRouter = buildRouter(aliceIdentity, aliceTorTransport, aliceWebRtc, clock, aliceLocalCall)
        val bobRouter = buildRouter(bobIdentity, bobTorTransport, bobWebRtc, clock, bobLocalCall)

        val serviceScope = CoroutineScope(SupervisorJob())
        val aliceRooms = callRoomRepository(room, aliceAccount, bobAccount)
        val bobRooms = callRoomRepository(room, aliceAccount, bobAccount)
        val aliceService = DefaultCallService(
            callCarrier = aliceRouter.calls,
            ownDevices = aliceRouter.ownDevices,
            media = RecordingCallMedia(),
            log = { _, _, _ -> }, // the call log is not under test here
            localCallState = aliceLocalCall,
            roomRepository = aliceRooms,
            roomChanges = MutableSharedFlow<RoomStateChange>(),
            localIdentity = FakeLocalIdentity(aliceAccount),
            config = aliceConfig,
            clock = clock,
            spaceViews = SpaceViewReader(aliceRooms, FakeSpaceRepository(), DefaultCryptoProvider()),
            roomEvents = NoopRoomEventProjector(),
        )
        val bobService = DefaultCallService(
            callCarrier = bobRouter.calls,
            ownDevices = bobRouter.ownDevices,
            media = RecordingCallMedia(),
            log = { _, _, _ -> }, // the call log is not under test here
            localCallState = bobLocalCall,
            roomRepository = bobRooms,
            roomChanges = MutableSharedFlow<RoomStateChange>(),
            localIdentity = FakeLocalIdentity(bobAccount),
            config = bobConfig,
            clock = clock,
            spaceViews = SpaceViewReader(bobRooms, FakeSpaceRepository(), DefaultCryptoProvider()),
            roomEvents = NoopRoomEventProjector(),
        )

        try {
            aliceService.start(serviceScope)
            bobService.start(serviceScope)
            bobRouter.start()
            aliceRouter.start()
            withTimeout(5.minutes) {
                aliceRouter.presence.localTransportStatus.first { it == LocalTransportStatus.Online }
                bobRouter.presence.localTransportStatus.first { it == LocalTransportStatus.Online }
            }

            aliceTorMap[bobPeer] = bobIdentity.resolveTorEndpointForDevice(bobPeer)!!
            bobTorMap[alicePeer] = aliceIdentity.resolveTorEndpointForDevice(alicePeer)!!
            aliceRouter.presence.announceOnline()
            bobRouter.presence.announceOnline()

            // Joined before the links are necessarily up: the link-up snapshot carries the presence if the send misses.
            assertEquals(Outcome.Published, aliceService.join(room))

            withTimeout(420_000L.milliseconds) {
                bobService.calls.first { calls ->
                    calls[room]?.participants?.any { it.account == aliceAccount } == true
                }
                bobService.ringing.first { room in it }
            }

            aliceService.leave()
            withTimeout(120_000L.milliseconds) {
                bobService.calls.first { room !in it }
            }
        } finally {
            runCatching { aliceService.stop() }
            runCatching { bobService.stop() }
            serviceScope.cancel()
            runCatching { aliceRouter.stop() }
            runCatching { bobRouter.stop() }
            aliceEngine.close()
            bobEngine.close()
            runCatching { deleteRecursively(aliceTorDir) }
            runCatching { deleteRecursively(bobTorDir) }
        }
    }

    private suspend fun callRoomRepository(room: RoomId, vararg accounts: AccountId): FakeRoomRepository =
        FakeRoomRepository(members = mapOf(room to accounts.toList())).also {
            it.ensureRoomExists(room, RoomType.TEXT_CHANNEL, "call")
        }

    private fun buildRouter(
        identity: FakeIdentityResolverForRouter,
        tor: TorTransport,
        webRtc: WebRtcTransport,
        clock: Clock,
        callPresence: CallPresenceSnapshotProvider,
    ): DefaultRouter {
        val torPeers = testTorPeers(identity, tor)
        val ctx = RoutingContext(
            localIdentity = identity,
            localDeviceId = identity.localDeviceId,
            devices = identity,
            torTransport = tor,
            webRtcTransport = webRtc,
            torPeers = torPeers,
            transportLimits = testTransportLimits(),
            fileLimits = FileLimits(220 * 1024, 220 * 1024, maxSealBytes = 64 * 1024),
            envelopeProtections = PassthroughFakeEnvelopeProtectionService(),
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
            readStates = null,
            callPresenceSnapshotProvider = callPresence,
            fileIngest = RefusingFilePorts(),
            fileRequests = RefusingFilePorts(),
            filePlaintext = FakeFilePlaintextSource(),
            fileSealStore = InMemoryFileSealStore(),
            fileTransferStore = InMemoryFileTransferStore(),
            fileIncomingStore = InMemoryFileIncomingStore(),
            filePullAttemptStore = InMemoryFilePullAttemptStore(),
            fcm = RecordingFcmClient(),
            webPush = RecordingWebPushClient(),
            pushGatewayCredentials = FakePushGatewayCredentials(),
        )
    }

    private fun deleteRecursively(path: Path) {
        if (SystemFileSystem.metadataOrNull(path)?.isDirectory == true) {
            SystemFileSystem.list(path).forEach { deleteRecursively(it) }
        }
        SystemFileSystem.delete(path, mustExist = false)
    }
}
