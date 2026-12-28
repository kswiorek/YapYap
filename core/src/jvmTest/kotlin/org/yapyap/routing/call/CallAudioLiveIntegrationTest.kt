package org.yapyap.routing.call

import dev.onvoid.webrtc.media.audio.CustomAudioSource
import dev.onvoid.webrtc.media.video.CustomVideoSource
import dev.onvoid.webrtc.media.video.NativeI420Buffer
import dev.onvoid.webrtc.media.video.VideoFrame
import io.ktor.client.webrtc.media.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.files.SystemTemporaryDirectory
import org.yapyap.crypto.e2ee.testTransportLimits
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.logging.AppLog
import org.yapyap.media.AudioOptions
import org.yapyap.media.CallMedia
import org.yapyap.media.DefaultMedia
import org.yapyap.media.JvmMediaNative
import org.yapyap.media.MediaConfig
import org.yapyap.media.MediaDeviceId
import org.yapyap.media.StreamLimit
import org.yapyap.media.VoiceGate
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.fold.room.RoomStateChange
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.call.CallParticipant
import org.yapyap.orchestrator.runtime.call.DefaultCallService
import org.yapyap.orchestrator.runtime.call.LocalCallState
import org.yapyap.orchestrator.runtime.call.PublishRefusal
import org.yapyap.orchestrator.space.SpaceViewReader
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.LocalSourceId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RemoteStreamId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.SourceKind
import org.yapyap.protocol.identity.DeviceIdentity
import org.yapyap.protocol.identity.EncryptionPublicKey
import org.yapyap.protocol.identity.SigningPublicKey
import org.yapyap.routing.call.port.CallPresenceSnapshotProvider
import org.yapyap.routing.presence.FakePeerAvailabilityStore
import org.yapyap.routing.router.DefaultRouter
import org.yapyap.routing.router.FakeFilePlaintextSource
import org.yapyap.routing.router.FakeFrontierSnapshotProvider
import org.yapyap.routing.router.FakeIdentityResolverForRouter
import org.yapyap.routing.router.FakeSyncPayloadProvider
import org.yapyap.routing.router.FileLimits
import org.yapyap.routing.router.InMemoryFileIncomingStore
import org.yapyap.routing.router.InMemoryFilePullAttemptStore
import org.yapyap.routing.router.InMemoryFileSealStore
import org.yapyap.routing.router.InMemoryFileTransferStore
import org.yapyap.routing.router.InMemoryPacketDeduplicator
import org.yapyap.routing.router.InMemorySyncAttemptStore
import org.yapyap.routing.router.LocalTransportStatus
import org.yapyap.routing.router.PassthroughFakeEnvelopeProtectionService
import org.yapyap.routing.router.RefusingFilePorts
import org.yapyap.routing.router.RouterConfig
import org.yapyap.routing.router.RoutingContext
import org.yapyap.routing.router.TrackingPacketOutbox
import org.yapyap.routing.router.testTorPeers
import org.yapyap.testfixtures.FakeLocalIdentity
import org.yapyap.testfixtures.FakePushGatewayCredentials
import org.yapyap.testfixtures.FakeRoomRepository
import org.yapyap.testfixtures.FakeSpaceRepository
import org.yapyap.testfixtures.NoOfferedIceServers
import org.yapyap.testfixtures.NoopRoomEventProjector
import org.yapyap.testfixtures.PrintingAppLogger
import org.yapyap.testfixtures.RecordingFcmClient
import org.yapyap.testfixtures.RecordingWebPushClient
import org.yapyap.transport.tor.backend.KmpTorBackend
import org.yapyap.transport.tor.backend.TorBackendConfig
import org.yapyap.transport.tor.transport.DefaultTorTransport
import org.yapyap.transport.tor.transport.TorTransport
import org.yapyap.transport.webrtc.backend.DefaultWebRtcBackend
import org.yapyap.transport.webrtc.backend.WebRtcBackendConfig
import org.yapyap.transport.webrtc.transport.DefaultWebRtcTransport
import org.yapyap.transport.webrtc.transport.WebRtcTransport
import org.yapyap.transport.webrtc.types.WebRtcMediaKind
import org.yapyap.transport.webrtc.types.WebRtcRemoteStreamEvent
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlin.uuid.Uuid

/**
 * Two live call nodes in one process: each has its own real Tor transport, WebRTC stack and media service
 * (headless audio: silence in, nowhere out), and they meet in one room's call. Checks that joining sends the
 * microphone to the other node, mute silences it, deafen stops received audio, and leaving closes it. Also checks
 * that a published camera reaches a watching peer, and that unwatching stops the upload. Also checks that a
 * published screen share reaches a watching peer with its own role, and that unpublishing it clears the streaming flag.
 *
 * Opt-in: `./gradlew :core:jvmTest -PintegrationTests=true`
 */
class CallAudioLiveIntegrationTest {

    @BeforeTest
    fun installLogger() = AppLog.init(PrintingAppLogger())

    @AfterTest
    fun resetLogger() = AppLog.reset()

    @Test
    fun twoNodes_call_micReachesPeer_muteSilences_leaveCloses() = runBlocking<Unit> {
        // Tor bootstrap and onion publication alone take about a minute here, as in the live router test.
        withTimeout(300.seconds) {
            val pair = startJoinedPair()
            try {
                val aliceNode = pair.alice
                val bobNode = pair.bob
                val aliceMic = pair.aliceMic
                val bobMic = pair.bobMic
                val bobEvents = pair.bobEvents
                val aliceEvents = pair.aliceEvents

                // Step 2: each side receives the other's microphone, enabled.
                val micAtBob = assertNotNull(
                    withTimeoutOrNull(60.seconds) { bobEvents.awaitMicFrom(ALICE_DEVICE) },
                    "bob received no microphone from alice within 60 s",
                )
                println("CallAudioLiveIntegrationTest: alice's mic reached bob after ${pair.bobJoinedAt.elapsedNow()}")
                // Both sides send audio, so a receiver's own transceiver may take the m-line: the role still arrives.
                assertEquals(SourceKind.MIC.trackId, micAtBob.trackId, "bob reads alice's track id from the SDP")
                val bobReceivesAlice = assertNotNull(bobNode.media.remoteTrack(micAtBob.stream))
                // Enabling runs on the media queue, after the call service sees the stream.
                awaitTrue(
                    "bob's track from alice enabled while bob is in the call",
                    10.seconds
                ) { bobReceivesAlice.enabled }

                val micAtAlice = assertNotNull(
                    withTimeoutOrNull(60.seconds) { aliceEvents.awaitMicFrom(BOB_DEVICE) },
                    "alice received no microphone from bob within 60 s",
                )
                assertEquals(SourceKind.MIC.trackId, micAtAlice.trackId, "alice reads bob's track id from the SDP")
                val aliceReceivesBob = assertNotNull(aliceNode.media.remoteTrack(micAtAlice.stream))
                awaitTrue(
                    "alice's track from bob enabled while alice is in the call",
                    10.seconds
                ) { aliceReceivesBob.enabled }

                // Step 3: mute turns alice's microphone off and on again.
                aliceNode.service.setMuted(true)
                val aliceTrack = assertNotNull(aliceNode.media.local(aliceMic))
                awaitTrue("muted microphone disabled", 10.seconds) { !aliceTrack.enabled }
                aliceNode.service.setMuted(false)
                awaitTrue("unmuted microphone enabled", 10.seconds) { aliceTrack.enabled }

                // Step 4: deafen stops bob's received audio, and undeafening restarts it.
                bobNode.service.setDeafened(true)
                awaitTrue("deafened bob's audio from alice disabled", 10.seconds) { !bobReceivesAlice.enabled }
                bobNode.service.setDeafened(false)
                awaitTrue("undeafened bob's audio from alice enabled", 10.seconds) { bobReceivesAlice.enabled }

                // Step 5: leaving closes the microphone; the leaver's received audio stops too.
                aliceNode.service.leave()
                assertNull(aliceNode.media.local(aliceMic), "alice's microphone is still open after leaving")

                bobNode.service.leave()
                assertNull(bobNode.media.local(bobMic), "bob's microphone is still open after leaving")
                bobNode.media.remoteTrack(micAtBob.stream)?.let {
                    awaitTrue("bob's audio stopped after leaving the call", 10.seconds) { !it.enabled }
                }
            } finally {
                withContext(NonCancellable) { pair.close() }
            }
        }
    }

    @Test
    fun twoNodes_call_watchedCameraReachesPeer_unwatchStopsUpload() = runBlocking<Unit> {
        withTimeout(300.seconds) {
            val pair = startJoinedPair()
            val aliceNode = pair.alice
            val bobNode = pair.bob
            val frameScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            var pushing: Job? = null
            try {
                // Step 2: alice publishes a synthetic camera, pushing moving frames until it is unpublished.
                val source = CustomVideoSource()
                val cameraLocal = addSyntheticVideo(aliceNode, SourceKind.CAMERA.trackId, source)
                pushing = frameScope.launch { pushMovingFrames(source) }

                // Step 3: publishing the open camera is accepted.
                assertEquals(Outcome.Published, aliceNode.service.publish(SourceKind.CAMERA, cameraLocal))

                // Step 4: bob watches alice's camera; the stream arrives enabled and listed in bob's call.
                bobNode.service.watch(ALICE_ACCOUNT, SourceKind.CAMERA)
                val cameraAtBob = assertNotNull(
                    withTimeoutOrNull(60.seconds) {
                        pair.bobEvents.awaitVideoFrom(ALICE_DEVICE, SourceKind.CAMERA.trackId)
                    },
                    "bob received no camera from alice within 60 s",
                )
                assertEquals(SourceKind.CAMERA.trackId, cameraAtBob.trackId, "bob reads alice's camera track id")
                val bobCamera = assertNotNull(bobNode.media.remoteTrack(cameraAtBob.stream))
                awaitTrue("alice's camera listed for bob's call", 10.seconds) {
                    bobNode.service.current.value?.peers?.any {
                        it.device == ALICE_DEVICE && it.streams[SourceKind.CAMERA] == cameraAtBob.stream
                    } == true
                }
                awaitTrue("bob's camera from alice enabled while watched", 10.seconds) { bobCamera.enabled }

                // Step 5: while watched, alice's video packets keep growing.
                val watchedBefore = aliceNode.videoPacketsSent(BOB_DEVICE)
                delay(2.seconds)
                val watchedAfter = aliceNode.videoPacketsSent(BOB_DEVICE)
                println(
                    "CallAudioLiveIntegrationTest: video packets sent while watched: " +
                        "$watchedBefore -> $watchedAfter (+${watchedAfter - watchedBefore} in 2 s)"
                )
                assertTrue(
                    watchedAfter - watchedBefore > 10,
                    "alice sent only ${watchedAfter - watchedBefore} video packets in 2 s while bob watched",
                )

                // Step 6: unwatching disables bob's track, and alice's upload stops after it.
                bobNode.service.stopWatching(ALICE_ACCOUNT, SourceKind.CAMERA)
                awaitTrue("bob's camera from alice disabled after unwatching", 10.seconds) { !bobCamera.enabled }
                delay(2.seconds)
                val pausedBefore = aliceNode.videoPacketsSent(BOB_DEVICE)
                delay(3.seconds)
                val pausedAfter = aliceNode.videoPacketsSent(BOB_DEVICE)
                println(
                    "CallAudioLiveIntegrationTest: video packets sent after unwatching: " +
                        "$pausedBefore -> $pausedAfter (+${pausedAfter - pausedBefore} in 3 s)"
                )
                assertTrue(
                    pausedAfter - pausedBefore <= 5,
                    "alice still sent ${pausedAfter - pausedBefore} video packets in 3 s after bob stopped watching",
                )

                // Step 7: stop pushing before the unpublish closes the source.
                pushing.cancelAndJoin()
                aliceNode.service.unpublish(SourceKind.CAMERA)
            } finally {
                withContext(NonCancellable) {
                    pushing?.cancelAndJoin()
                    frameScope.cancel()
                    pair.close()
                }
            }
        }
    }

    @Test
    fun twoNodes_call_watchedScreenReachesPeer_withItsRole() = runBlocking<Unit> {
        withTimeout(300.seconds) {
            val pair = startJoinedPair()
            val aliceNode = pair.alice
            val bobNode = pair.bob
            val room = pair.room
            val frameScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            var pushing: Job? = null
            try {
                // Step 2: alice shares a synthetic screen, pushing moving frames until it is unpublished.
                val source = CustomVideoSource()
                val screenLocal = addSyntheticVideo(aliceNode, SourceKind.SCREEN.trackId, source)
                pushing = frameScope.launch { pushMovingFrames(source) }

                // Step 3: publishing the open screen is accepted, and bob sees it streaming (not a camera).
                assertEquals(Outcome.Published, aliceNode.service.publish(SourceKind.SCREEN, screenLocal))
                awaitTrue("alice's screen share listed as streaming in bob's call", 10.seconds) {
                    bobNode.participant(room, ALICE_ACCOUNT)?.streaming == true
                }
                assertTrue(
                    bobNode.participant(room, ALICE_ACCOUNT)?.camera != true,
                    "bob sees alice's camera on while only her screen is published",
                )

                // Step 4: bob watches alice's screen; the stream arrives with its role and is listed in bob's call.
                val watchStarted = TimeSource.Monotonic.markNow()
                bobNode.service.watch(ALICE_ACCOUNT, SourceKind.SCREEN)
                val screenAtBob = assertNotNull(
                    withTimeoutOrNull(60.seconds) {
                        pair.bobEvents.awaitVideoFrom(ALICE_DEVICE, SourceKind.SCREEN.trackId)
                    },
                    "bob received no screen from alice within 60 s",
                )
                println(
                    "CallAudioLiveIntegrationTest: alice's screen reached bob after ${watchStarted.elapsedNow()}"
                )
                val bobScreen = assertNotNull(bobNode.media.remoteTrack(screenAtBob.stream))
                awaitTrue("alice's screen listed for bob's call", 10.seconds) {
                    bobNode.service.current.value?.peers?.any {
                        it.device == ALICE_DEVICE && it.streams[SourceKind.SCREEN] == screenAtBob.stream
                    } == true
                }
                awaitTrue("bob's screen from alice enabled while watched", 10.seconds) { bobScreen.enabled }

                // Step 5: alice's own participant lists bob as a watcher of her screen.
                awaitTrue("bob listed as watching alice's screen", 10.seconds) {
                    aliceNode.participant(room, ALICE_ACCOUNT)?.watchers?.get(SourceKind.SCREEN)
                        ?.contains(BOB_ACCOUNT) == true
                }

                // Step 6: stopping the watch disables bob's track and removes bob from alice's watchers.
                bobNode.service.stopWatching(ALICE_ACCOUNT, SourceKind.SCREEN)
                awaitTrue("bob's screen from alice disabled after stopping the watch", 10.seconds) {
                    !bobScreen.enabled
                }
                awaitTrue("bob no longer listed as watching alice's screen", 10.seconds) {
                    aliceNode.participant(room, ALICE_ACCOUNT)?.watchers?.get(SourceKind.SCREEN)
                        ?.contains(BOB_ACCOUNT) != true
                }

                // Step 7: watching again resumes the stream: bob's track is enabled and frames reach it again.
                val bobFrames = countFrames(bobNode.media, screenAtBob.stream)
                bobNode.service.watch(ALICE_ACCOUNT, SourceKind.SCREEN)
                awaitTrue("bob's screen from alice enabled again when watched again", 10.seconds) { bobScreen.enabled }
                val rewatched = bobFrames.get()
                awaitTrue("frames of alice's screen reach bob after watching again", 20.seconds) {
                    bobFrames.get() > rewatched + 10
                }

                // Step 8: stop pushing before the unpublish closes the source; bob then sees her stop streaming.
                pushing.cancelAndJoin()
                aliceNode.service.unpublish(SourceKind.SCREEN)
                awaitTrue("bob sees alice stop streaming her screen", 10.seconds) {
                    bobNode.participant(room, ALICE_ACCOUNT)?.streaming == false
                }

                // Step 9: a new share reaches bob, still a screen: it takes the old sender over, keeping the role.
                val secondSource = CustomVideoSource()
                val secondLocal = addSyntheticVideo(aliceNode, SourceKind.SCREEN.trackId, secondSource)
                pushing = frameScope.launch { pushMovingFrames(secondSource) }
                assertEquals(Outcome.Published, aliceNode.service.publish(SourceKind.SCREEN, secondLocal))
                awaitTrue("alice's second screen listed for bob's call", 30.seconds) {
                    bobNode.service.current.value?.peers?.any {
                        it.device == ALICE_DEVICE && it.streams[SourceKind.SCREEN] != null
                    } == true
                }
                val secondStream = bobNode.service.current.value!!.peers
                    .first { it.device == ALICE_DEVICE }.streams.getValue(SourceKind.SCREEN)
                val secondTrack = assertNotNull(bobNode.media.remoteTrack(secondStream))
                val secondFrames = countFrames(bobNode.media, secondStream)
                awaitTrue("frames of alice's second screen reach bob", 30.seconds) { secondFrames.get() > 10 }
                pushing.cancelAndJoin()
                aliceNode.service.unpublish(SourceKind.SCREEN)
                println("CallAudioLiveIntegrationTest: screen share watched and unpublished across both nodes")
            } finally {
                withContext(NonCancellable) {
                    pushing?.cancelAndJoin()
                    frameScope.cancel()
                    pair.close()
                }
            }
        }
    }

    @Test
    fun twoNodes_call_watchedScreenCarriesItsSound() = runBlocking<Unit> {
        withTimeout(300.seconds) {
            val pair = startJoinedPair()
            val aliceNode = pair.alice
            val bobNode = pair.bob
            val pushScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val pushing = mutableListOf<Job>()
            try {
                // Step 2: alice shares a synthetic screen with a synthetic tone as its sound.
                val screen = CustomVideoSource()
                val screenLocal = addSyntheticVideo(aliceNode, SourceKind.SCREEN.trackId, screen)
                pushing += pushScope.launch { pushMovingFrames(screen) }
                val sound = CustomAudioSource()
                val soundLocal = addSyntheticAudio(aliceNode, SourceKind.SCREEN_AUDIO.trackId, sound)
                pushing += pushScope.launch { pushTone(sound) }

                // Step 3: the sound is refused before its screen, and published with it.
                assertEquals(
                    Outcome.Refused(PublishRefusal.NO_SCREEN),
                    aliceNode.service.publish(SourceKind.SCREEN_AUDIO, soundLocal),
                )
                assertEquals(Outcome.Published, aliceNode.service.publish(SourceKind.SCREEN, screenLocal))
                assertEquals(Outcome.Published, aliceNode.service.publish(SourceKind.SCREEN_AUDIO, soundLocal))

                // Step 4: watching the screen brings its sound, with its role, switched on, and packets flow.
                bobNode.service.watch(ALICE_ACCOUNT, SourceKind.SCREEN)
                val soundAtBob = assertNotNull(
                    withTimeoutOrNull(60.seconds) {
                        pair.bobEvents.awaitStreamFrom(
                            ALICE_DEVICE,
                            WebRtcMediaKind.AUDIO,
                            SourceKind.SCREEN_AUDIO.trackId
                        )
                    },
                    "bob received no screen sound from alice within 60 s",
                )
                awaitTrue("alice's screen sound listed for bob's call", 10.seconds) {
                    bobNode.service.current.value?.peers?.any {
                        it.device == ALICE_DEVICE && it.streams[SourceKind.SCREEN_AUDIO] == soundAtBob.stream
                    } == true
                }
                val bobSound = assertNotNull(bobNode.media.remoteTrack(soundAtBob.stream))
                awaitTrue("bob's screen sound from alice enabled while watched", 10.seconds) { bobSound.enabled }
                val before = bobNode.packetsReceived(ALICE_DEVICE, soundAtBob.stream)
                awaitTrue("packets of alice's screen sound reach bob", 20.seconds) {
                    runBlocking { bobNode.packetsReceived(ALICE_DEVICE, soundAtBob.stream) } > before + 50
                }

                // Step 5: stopping the watch switches the sound off with the screen.
                bobNode.service.stopWatching(ALICE_ACCOUNT, SourceKind.SCREEN)
                awaitTrue("bob's screen sound from alice disabled after stopping the watch", 10.seconds) {
                    !bobSound.enabled
                }

                // Step 6: unpublishing the screen closes its sound too.
                pushing.forEach { it.cancelAndJoin() }
                aliceNode.service.unpublish(SourceKind.SCREEN)
                assertEquals(emptyMap(), aliceNode.service.current.value?.self?.published)
                assertFalse(aliceNode.media.isOpen(soundLocal), "alice's screen sound still open after the screen went")
                println("CallAudioLiveIntegrationTest: screen sound carried to a watcher and closed with its screen")
            } finally {
                withContext(NonCancellable) {
                    pushing.forEach { it.cancelAndJoin() }
                    pushScope.cancel()
                    pair.close()
                }
            }
        }
    }

    /**
     * Starts two nodes, has both join one room's call, and waits until each sees the other in the call. The caller
     * owns the result and closes it; a failure here closes what was built.
     */
    private suspend fun startJoinedPair(): LiveCallPair {
        val room = RoomId(Uuid.random())
        val clock = Clock.System
        val mediaScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val eventScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var alice: Node? = null
        var bob: Node? = null
        try {
            val aliceNode = buildNode(
                device = ALICE_DEVICE,
                account = ALICE_ACCOUNT,
                peerDevice = BOB_DEVICE,
                peerAccount = BOB_ACCOUNT,
                room = room,
                clock = clock,
                mediaScope = mediaScope,
            )
            alice = aliceNode
            val bobNode = buildNode(
                device = BOB_DEVICE,
                account = BOB_ACCOUNT,
                peerDevice = ALICE_DEVICE,
                peerAccount = ALICE_ACCOUNT,
                room = room,
                clock = clock,
                mediaScope = mediaScope,
            )
            bob = bobNode

            // Bob's remote streams are collected from before any join, so no Added is missed.
            val bobEvents = Channel<WebRtcRemoteStreamEvent>(Channel.UNLIMITED)
            val aliceEvents = Channel<WebRtcRemoteStreamEvent>(Channel.UNLIMITED)
            eventScope.launch(start = CoroutineStart.UNDISPATCHED) {
                bobNode.webRtc.remoteStreamEvents.collect { bobEvents.send(it) }
            }
            eventScope.launch(start = CoroutineStart.UNDISPATCHED) {
                aliceNode.webRtc.remoteStreamEvents.collect { aliceEvents.send(it) }
            }

            aliceNode.service.start(serviceScope)
            bobNode.service.start(serviceScope)
            bobNode.router.start()
            aliceNode.router.start()
            aliceNode.router.presence.localTransportStatus.first { it == LocalTransportStatus.Online }
            bobNode.router.presence.localTransportStatus.first { it == LocalTransportStatus.Online }

            aliceNode.torMap[BOB_DEVICE] = bobNode.identity.resolveTorEndpointForDevice(BOB_DEVICE)!!
            bobNode.torMap[ALICE_DEVICE] = aliceNode.identity.resolveTorEndpointForDevice(ALICE_DEVICE)!!
            aliceNode.router.presence.announceOnline()
            bobNode.router.presence.announceOnline()

            // Headless audio has no speech, so the microphone is gated by push-to-talk here: it is on unless muted.
            aliceNode.service.setInput(null, AudioOptions(), VoiceGate.PushToTalk)
            bobNode.service.setInput(null, AudioOptions(), VoiceGate.PushToTalk)

            // Step 1: alice joins, bob sees her, bob joins, and each sees the other in the call.
            assertEquals(Outcome.Published, aliceNode.service.join(room))
            val aliceMic = aliceNode.micSpy.openedMics.single()
            awaitTrue("bob to see alice in the call") {
                bobNode.service.calls.value[room]?.participants?.any { it.account == ALICE_ACCOUNT } == true
            }

            val bobJoinedAt = TimeSource.Monotonic.markNow()
            assertEquals(Outcome.Published, bobNode.service.join(room))
            val bobMic = bobNode.micSpy.openedMics.single()
            awaitTrue("alice to see bob in the call") {
                aliceNode.service.calls.value[room]?.participants?.any { it.account == BOB_ACCOUNT } == true
            }

            return LiveCallPair(
                room = room,
                alice = aliceNode,
                bob = bobNode,
                aliceMic = aliceMic,
                bobMic = bobMic,
                bobJoinedAt = bobJoinedAt,
                aliceEvents = aliceEvents,
                bobEvents = bobEvents,
                scopes = listOf(serviceScope, eventScope, mediaScope),
            )
        } catch (e: Throwable) {
            withContext(NonCancellable) {
                alice?.close()
                bob?.close()
                serviceScope.cancel()
                eventScope.cancel()
                mediaScope.cancel()
            }
            throw e
        }
    }

    private suspend fun buildNode(
        device: PeerId,
        account: AccountId,
        peerDevice: PeerId,
        peerAccount: AccountId,
        room: RoomId,
        clock: Clock,
        mediaScope: CoroutineScope,
    ): Node {
        val torDir = Path(SystemTemporaryDirectory, "yapyap-call-audio-${Uuid.random()}")
        SystemFileSystem.createDirectories(torDir)
        val torConfig = MutableStateFlow(TorBackendConfig(startupTimeout = 180.seconds))
        val webRtcConfig = MutableStateFlow(WebRtcBackendConfig())
        val torTransport = DefaultTorTransport(KmpTorBackend(torStateRootPath = torDir, config = torConfig))

        val native = JvmMediaNative(JvmMediaNative.audioModule(withSound = false), MediaConfig())
        val media = DefaultMedia(native, mediaScope)
        val webRtc = DefaultWebRtcTransport(
            DefaultWebRtcBackend(
                webRtcConfig,
                native.engine,
                networkMonitor = null,
                mediaTracks = media,
                iceServerSource = NoOfferedIceServers,
            )
        )

        val torMap = mutableMapOf<PeerId, TorEndpoint>()
        val identity = FakeIdentityResolverForRouter(
            localDevice = localDevice(device),
            peersByAccount = mapOf(peerAccount to listOf(peerDevice)),
            torByPeer = torMap,
            localAccount = account,
        )

        val roomRepository = FakeRoomRepository(members = mapOf(room to listOf(ALICE_ACCOUNT, BOB_ACCOUNT)))
        roomRepository.ensureRoomExists(room, RoomType.TEXT_CHANNEL, "call")
        val config = MutableStateFlow(OrchestratorConfig())
        val localCall = LocalCallState(roomRepository, clock, config)
        val router = buildRouter(identity, torTransport, webRtc, clock, localCall)

        val micSpy = RecordingMicMedia(media)
        val service = DefaultCallService(
            callCarrier = router.calls,
            ownDevices = router.ownDevices,
            media = micSpy,
            log = { _, _, _ -> }, // the call log is not under test here
            localCallState = localCall,
            roomRepository = roomRepository,
            roomChanges = MutableSharedFlow<RoomStateChange>(),
            localIdentity = FakeLocalIdentity(account),
            config = config,
            clock = clock,
            spaceViews = SpaceViewReader(roomRepository, FakeSpaceRepository(), DefaultCryptoProvider()),
            roomEvents = NoopRoomEventProjector(),
        )
        return Node(
            torDir = torDir,
            native = native,
            media = media,
            webRtc = webRtc,
            identity = identity,
            torMap = torMap,
            micSpy = micSpy,
            router = router,
            service = service,
        )
    }

    private fun localDevice(peer: PeerId): DeviceIdentity =
        DeviceIdentity(
            deviceId = peer,
            signingKey = SigningPublicKey(byteArrayOf(1)),
            encryptionKey = EncryptionPublicKey(byteArrayOf(2)),
        )

    private fun buildRouter(
        identity: FakeIdentityResolverForRouter,
        tor: TorTransport,
        webRtc: WebRtcTransport,
        clock: Clock,
        callPresence: CallPresenceSnapshotProvider,
    ): DefaultRouter {
        val ctx = RoutingContext(
            localIdentity = identity,
            localDeviceId = identity.localDeviceId,
            devices = identity,
            torTransport = tor,
            webRtcTransport = webRtc,
            torPeers = testTorPeers(identity, tor),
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

    private companion object {
        val ALICE_DEVICE = PeerId("routeraliceaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
        val BOB_DEVICE = PeerId("routerbobbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")
        val ALICE_ACCOUNT = AccountId("alice-acct")
        val BOB_ACCOUNT = AccountId("bob-live-account")
    }
}

/** Two live call nodes that have joined one call and see each other in it. [close] tears both down, then the scopes. */
private class LiveCallPair(
    val room: RoomId,
    val alice: Node,
    val bob: Node,
    val aliceMic: LocalSourceId,
    val bobMic: LocalSourceId,
    val bobJoinedAt: TimeSource.Monotonic.ValueTimeMark,
    val aliceEvents: Channel<WebRtcRemoteStreamEvent>,
    val bobEvents: Channel<WebRtcRemoteStreamEvent>,
    private val scopes: List<CoroutineScope>,
) {
    suspend fun close() {
        alice.close()
        bob.close()
        scopes.forEach { it.cancel() }
    }
}

/** One live call node: its own Tor, WebRTC, media and call service. [close] stops the call and the router first. */
private class Node(
    val torDir: Path,
    val native: JvmMediaNative,
    val media: DefaultMedia,
    val webRtc: DefaultWebRtcTransport,
    val identity: FakeIdentityResolverForRouter,
    val torMap: MutableMap<PeerId, TorEndpoint>,
    val micSpy: RecordingMicMedia,
    val router: DefaultRouter,
    val service: DefaultCallService,
) {
    suspend fun close() {
        runCatching { service.stop() }
        runCatching { router.stop() }
        runCatching { media.stop() }
        runCatching { deleteRecursively(torDir) }
    }

    /** The packets this node received of [stream] from [peer], as the transport counts them now; 0 before any. */
    suspend fun packetsReceived(peer: PeerId, stream: RemoteStreamId): Long =
        webRtc.stats(peer)?.inbound?.firstOrNull { it.stream == stream }?.packetsReceived ?: 0

    /** This node's view of [account] in [room]'s call, or null when it is not listed there. */
    fun participant(room: RoomId, account: AccountId): CallParticipant? =
        service.calls.value[room]?.participants?.firstOrNull { it.account == account }

    /** Sends this node's video packets to [peer] as the transport counts them now, summed over every video sender. */
    suspend fun videoPacketsSent(peer: PeerId): Long {
        val stats = assertNotNull(webRtc.stats(peer), "no transport stats toward $peer")
        return stats.outbound.filter { it.kind == WebRtcMediaKind.VIDEO }.sumOf { it.packetsSent }
    }
}

/**
 * Passes every call to [delegate] and records the microphones it opened, so the test can find each one's track
 * by id.
 */
private class RecordingMicMedia(private val delegate: CallMedia) : CallMedia {
    val openedMics = mutableListOf<LocalSourceId>()

    override suspend fun openMic(options: AudioOptions): LocalSourceId? =
        delegate.openMic(options)?.also { openedMics += it }

    override fun setSourceEnabled(source: LocalSourceId, enabled: Boolean) =
        delegate.setSourceEnabled(source, enabled)

    override fun isOpen(source: LocalSourceId): Boolean = delegate.isOpen(source)

    override fun closeSource(source: LocalSourceId) = delegate.closeSource(source)

    override fun limited(source: LocalSourceId, limits: Set<StreamLimit>): Map<StreamLimit, LocalSourceId> =
        delegate.limited(source, limits)

    override val endedSources: Flow<LocalSourceId> get() = delegate.endedSources

    override fun setStreamEnabled(stream: RemoteStreamId, enabled: Boolean) = delegate.setStreamEnabled(stream, enabled)

    override fun setStreamVolume(stream: RemoteStreamId, volume: Double) = delegate.setStreamVolume(stream, volume)

    override fun setCaptureDevice(device: MediaDeviceId?) = delegate.setCaptureDevice(device)

    override fun speech(gate: VoiceGate.VoiceActivity, levels: Flow<Double>): Flow<Boolean> =
        delegate.speech(gate, levels)
}

/**
 * Takes events until an audio stream from [peer] is added, skipping any other event. Matched by kind: a received
 * track's id is the sender's own only when the receiver had no transceiver of its own to reuse (design §13.1).
 */
private suspend fun Channel<WebRtcRemoteStreamEvent>.awaitMicFrom(peer: PeerId): WebRtcRemoteStreamEvent.Added {
    while (true) {
        val event = receive()
        if (event is WebRtcRemoteStreamEvent.Added && event.peer == peer && event.kind == WebRtcMediaKind.AUDIO) return event
    }
}

/** Takes events until a video stream from [peer] with track id [trackId] is added, skipping any other event. */
private suspend fun Channel<WebRtcRemoteStreamEvent>.awaitVideoFrom(
    peer: PeerId,
    trackId: String,
): WebRtcRemoteStreamEvent.Added {
    while (true) {
        val event = receive()
        if (event is WebRtcRemoteStreamEvent.Added &&
            event.peer == peer &&
            event.kind == WebRtcMediaKind.VIDEO &&
            event.trackId == trackId
        ) return event
    }
}

/** Takes events until a [kind] stream from [peer] with track id [trackId] is added, skipping any other event. */
private suspend fun Channel<WebRtcRemoteStreamEvent>.awaitStreamFrom(
    peer: PeerId,
    kind: WebRtcMediaKind,
    trackId: String,
): WebRtcRemoteStreamEvent.Added {
    while (true) {
        val event = receive()
        if (event is WebRtcRemoteStreamEvent.Added && event.peer == peer && event.kind == kind && event.trackId == trackId) {
            return event
        }
    }
}

/** Adds [source] to [node]'s media as an audio track named [trackId]; the track is disposed with the source. */
private fun addSyntheticAudio(node: Node, trackId: String, source: CustomAudioSource): LocalSourceId {
    val track = node.native.factory.createAudioTrack(trackId, source)
    return node.media.addLocal(
        JvmAudioTrack(track, onDispose = {
            track.dispose()
            source.dispose()
        })
    )
}

/** Pushes a 440 Hz tone into [source], 10 ms at a time, until cancelled; cancel it before the source is closed. */
private suspend fun pushTone(source: CustomAudioSource) {
    var sample = 0L
    val block = ByteArray(TONE_FRAMES * 4)
    while (true) {
        for (i in 0 until TONE_FRAMES) {
            val value = (8000 * sin(2 * PI * 440 * sample++ / 48000)).toInt()
            for (channel in 0..1) {
                block[4 * i + 2 * channel] = value.toByte()
                block[4 * i + 2 * channel + 1] = (value shr 8).toByte()
            }
        }
        source.pushAudio(block, 16, 48000, 2, TONE_FRAMES)
        delay(10.milliseconds)
    }
}

private const val TONE_FRAMES = 480

/** Adds [source] to [node]'s media as a video track named [trackId]; the track is disposed with the source. */
private fun addSyntheticVideo(node: Node, trackId: String, source: CustomVideoSource): LocalSourceId {
    val track = node.native.factory.createVideoTrack(trackId, source)
    return node.media.addLocal(
        JvmVideoTrack(track, onDispose = {
            track.dispose()
            source.dispose()
        })
    )
}

/**
 * Counts the frames a received [stream] hands a renderer (`Media.showVideo`) from now on, converting each the way
 * the GUI does; the renderer goes when the stream ends.
 */
private fun countFrames(media: DefaultMedia, stream: RemoteStreamId): AtomicInteger {
    val frames = AtomicInteger()
    var pixels = ByteArray(0)
    assertNotNull(
        media.showVideo(stream) { frame ->
            if (pixels.size != frame.width * frame.height * 4) pixels = ByteArray(frame.width * frame.height * 4)
            frame.writeBgra(pixels)
            frames.incrementAndGet()
        },
        "no video behind $stream",
    )
    return frames
}

private const val CAMERA_WIDTH = 320
private const val CAMERA_HEIGHT = 180

/** Pushes a moving gradient into [source] every 33 ms until cancelled; cancel it before the source is closed. */
private suspend fun pushMovingFrames(source: CustomVideoSource) {
    var frameNumber = 0
    while (true) {
        val buffer = NativeI420Buffer.allocate(CAMERA_WIDTH, CAMERA_HEIGHT)
        fillMovingGradient(buffer, frameNumber++)
        val frame = VideoFrame(buffer, System.nanoTime())
        source.pushFrame(frame)
        frame.release()
        delay(33.milliseconds)
    }
}

/** Luma is a gradient shifted by [frame], chroma is neutral grey: content changes every frame. */
private fun fillMovingGradient(buffer: NativeI420Buffer, frame: Int) {
    val luma = buffer.dataY
    for (row in 0 until buffer.height) {
        for (column in 0 until buffer.width) {
            luma.put(row * buffer.strideY + column, (row + column + frame).toByte())
        }
    }
    val chromaU = buffer.dataU
    for (i in 0 until chromaU.capacity()) chromaU.put(i, 128.toByte())
    val chromaV = buffer.dataV
    for (i in 0 until chromaV.capacity()) chromaV.put(i, 128.toByte())
}

/** Polls [check] every 100 ms; fails with [what] when it is still false after [timeout]. */
private suspend fun awaitTrue(what: String, timeout: Duration = 60.seconds, check: () -> Boolean) {
    val settled = withTimeoutOrNull(timeout) {
        while (!check()) delay(100.milliseconds)
        true
    }
    assertTrue(settled == true, "Timed out after $timeout waiting for $what")
}

private fun deleteRecursively(path: Path) {
    if (SystemFileSystem.metadataOrNull(path)?.isDirectory == true) {
        SystemFileSystem.list(path).forEach { deleteRecursively(it) }
    }
    SystemFileSystem.delete(path, mustExist = false)
}
