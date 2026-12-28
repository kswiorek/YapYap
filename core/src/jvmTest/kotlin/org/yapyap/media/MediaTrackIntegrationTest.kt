package org.yapyap.media

import dev.onvoid.webrtc.PeerConnectionFactory
import dev.onvoid.webrtc.media.audio.CustomAudioSource
import dev.onvoid.webrtc.media.audio.HeadlessAudioDeviceModule
import dev.onvoid.webrtc.media.video.CustomVideoSource
import io.ktor.client.webrtc.media.*
import kotlinx.coroutines.CompletableDeferred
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.SourceKind
import org.yapyap.testfixtures.NoOfferedIceServers
import org.yapyap.protocol.envelopes.WebRtcSignal
import org.yapyap.protocol.envelopes.WebRtcSignalKind
import org.yapyap.transport.webrtc.backend.DefaultWebRtcBackend
import org.yapyap.transport.webrtc.backend.WebRtcBackendConfig
import org.yapyap.transport.webrtc.transport.DefaultWebRtcTransport
import org.yapyap.transport.webrtc.types.WebRtcMediaKind
import org.yapyap.transport.webrtc.types.WebRtcRemoteStreamEvent
import org.yapyap.transport.webrtc.types.WebRtcSessionPhase
import kotlin.concurrent.Volatile
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Two real WebRTC peers in one process, with synthetic audio and no sound card. Opt-in: run with
 * `-PintegrationTests=true` (see the test task filter in `core/build.gradle.kts`).
 */
class MediaTrackIntegrationTest {

    @Test
    fun attachTrack_connectedSession_trackArrivesWithItsId() = runBlocking<Unit> {
        withTimeout(60.seconds) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val peers = TwoPeers(scope)
            val mic = SyntheticMic(peers.alice.native.factory)
            try {
                peers.connect()
                val sourceId = peers.alice.media.addLocal(mic.track)
                peers.alice.backend.attachTrack(bobPeer, sourceId)

                val added = assertIs<WebRtcRemoteStreamEvent.Added>(peers.nextEvent())
                assertEquals(alicePeer, added.peer)
                assertEquals(WebRtcMediaKind.AUDIO, added.kind)
                assertEquals(MIC_TRACK_ID, added.trackId)
                val received = assertNotNull(peers.bob.media.remoteTrack(added.stream))
                assertEquals(MIC_TRACK_ID, received.id)

                mic.startPushing(scope)
                delay(2.seconds)
            } finally {
                withContext(NonCancellable) {
                    mic.stopPushing()
                    peers.close()
                    mic.dispose()
                    scope.cancel()
                }
            }
        }
    }

    @Test
    fun closeSession_withRemoteStream_endsStream() = runBlocking<Unit> {
        withTimeout(60.seconds) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val peers = TwoPeers(scope)
            val mic = SyntheticMic(peers.alice.native.factory)
            try {
                peers.connect()
                val sourceId = peers.alice.media.addLocal(mic.track)
                peers.alice.backend.attachTrack(bobPeer, sourceId)
                val added = assertIs<WebRtcRemoteStreamEvent.Added>(peers.nextEvent())

                peers.bob.backend.closeSession(alicePeer)

                val ended = assertIs<WebRtcRemoteStreamEvent.Ended>(peers.nextEvent())
                assertEquals(alicePeer, ended.peer)
                assertEquals(added.stream, ended.stream)
                assertNull(peers.bob.media.remoteTrack(added.stream))
            } finally {
                withContext(NonCancellable) {
                    peers.close()
                    mic.dispose()
                    scope.cancel()
                }
            }
        }
    }

    @Test
    fun detachTrack_thenAttach_resumesWithoutNewStream() = runBlocking<Unit> {
        withTimeout(60.seconds) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val peers = TwoPeers(scope)
            val mic = SyntheticMic(peers.alice.native.factory)
            try {
                peers.connect()
                val sourceId = peers.alice.media.addLocal(mic.track)
                peers.alice.backend.attachTrack(bobPeer, sourceId)
                val added = assertIs<WebRtcRemoteStreamEvent.Added>(peers.nextEvent())
                mic.startPushing(scope)

                peers.alice.backend.detachTrack(bobPeer, sourceId)
                peers.alice.backend.attachTrack(bobPeer, sourceId)

                assertNull(withTimeoutOrNull(2.seconds) { peers.nextEvent() })
                assertNotNull(peers.bob.media.remoteTrack(added.stream))
            } finally {
                withContext(NonCancellable) {
                    mic.stopPushing()
                    peers.close()
                    mic.dispose()
                    scope.cancel()
                }
            }
        }
    }

    @Test
    fun attachTrack_mutedMicrophonesBothWays_sendHardlyAnyPackets() = runBlocking<Unit> {
        withTimeout(60.seconds) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val peers = TwoPeers(scope)
            val mics = listOf(SyntheticMic(peers.alice.native.factory), SyntheticMic(peers.bob.native.factory))
            // What each of them receives in [time].
            suspend fun packetsIn(time: Duration): List<Long> {
                suspend fun received() = listOf(peers.alice to bobPeer, peers.bob to alicePeer).map { (peer, other) ->
                    checkNotNull(peer.backend.stats(other)).inbound.sumOf { it.packetsReceived }
                }
                val before = received()
                delay(time)
                return received().zip(before) { after, earlier -> after - earlier }
            }
            try {
                peers.connect()
                peers.alice.backend.attachTrack(bobPeer, peers.alice.media.addLocal(mics[0].track))
                assertIs<WebRtcRemoteStreamEvent.Added>(peers.nextEvent())
                peers.bob.backend.attachTrack(alicePeer, peers.bob.media.addLocal(mics[1].track))
                assertIs<WebRtcRemoteStreamEvent.Added>(peers.nextAliceEvent())
                mics.forEach { it.startPushing(scope) }
                delay(2.seconds)
                val heard = packetsIn(3.seconds)
                mics.forEach { it.track.enable(false) }
                delay(1.seconds)
                val muted = packetsIn(3.seconds)

                assertTrue(heard.all { it > 100 }, "A microphone that is heard sends 50 packets a second, not $heard in 3 s")
                assertTrue(muted.all { it < 20 }, "A muted one sends one every 400 ms, not $muted in 3 s")
            } finally {
                withContext(NonCancellable) {
                    mics.forEach { it.stopPushing() }
                    peers.close()
                    mics.forEach { it.dispose() }
                    scope.cancel()
                }
            }
        }
    }

    @Test
    fun staleAnswerToARolledBackOffer_isIgnored_andTheNextAnswerConnects() = runBlocking<Unit> {
        withTimeout(60.seconds) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val peers = TwoPeers(scope)
            val mic = SyntheticMic(peers.alice.native.factory)
            try {
                peers.connect()
                val staleAnswer = peers.initialAnswer.await()
                peers.holdBobAnswers = true

                val sourceId = peers.alice.media.addLocal(mic.track)
                peers.alice.backend.attachTrack(bobPeer, sourceId)
                // Bob's real answer waits; Alice is in HAVE_LOCAL_OFFER for the renegotiation offer, which now has
                // an audio m-line the initial answer never carried.
                val realAnswer = peers.heldBobAnswers.receive()
                val staleMedia = staleAnswer.payload.decodeToString().mediaLines()
                val realMedia = realAnswer.payload.decodeToString().mediaLines()
                kotlin.test.assertNotEquals(staleMedia, realMedia)
                peers.alice.transport.handleSignal(staleAnswer)
                peers.alice.transport.handleSignal(realAnswer)

                val added = assertIs<WebRtcRemoteStreamEvent.Added>(peers.nextEvent())
                assertEquals(alicePeer, added.peer)
                assertEquals(WebRtcMediaKind.AUDIO, added.kind)
                assertEquals(MIC_TRACK_ID, added.trackId)
                // The deferred failure a bad answer schedules would otherwise land after the stream event.
                delay(500.milliseconds)
                assertEquals(WebRtcSessionPhase.CONNECTED, peers.alice.transport.sessionStates.value[bobPeer]?.phase)
                assertEquals(WebRtcSessionPhase.CONNECTED, peers.bob.transport.sessionStates.value[alicePeer]?.phase)
            } finally {
                withContext(NonCancellable) {
                    peers.close()
                    mic.dispose()
                    scope.cancel()
                }
            }
        }
    }

    @Test
    fun attachTrack_firstVideoAfterPeerVideo_keepsTheSendersOwnId() = runBlocking<Unit> {
        withTimeout(60.seconds) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val peers = TwoPeers(scope)
            val camera = SyntheticVideo(peers.alice.native.factory, SourceKind.CAMERA.trackId)
            val screen = SyntheticVideo(peers.bob.native.factory, SourceKind.SCREEN.trackId)
            try {
                peers.connect()
                // Alice's camera is negotiated first, so bob ends up with a video transceiver that has no sender
                // track of its own (the one libwebrtc created while answering alice's offer).
                peers.alice.backend.attachTrack(bobPeer, peers.alice.media.addLocal(camera.track))
                val cameraAtBob = assertIs<WebRtcRemoteStreamEvent.Added>(peers.nextEvent())
                assertEquals(SourceKind.CAMERA.trackId, cameraAtBob.trackId)

                // Bob's screen is the first video bob sends: its role must reach alice unchanged. addTrack would
                // reuse that empty transceiver and inherit its random sender id, hiding the role.
                peers.bob.backend.attachTrack(alicePeer, peers.bob.media.addLocal(screen.track))
                val screenAtAlice = assertIs<WebRtcRemoteStreamEvent.Added>(peers.nextAliceEvent())
                assertEquals(SourceKind.SCREEN.trackId, screenAtAlice.trackId)
            } finally {
                withContext(NonCancellable) {
                    peers.close()
                    camera.dispose()
                    screen.dispose()
                    scope.cancel()
                }
            }
        }
    }
}

private val alicePeer = PeerId("a".repeat(64))
private val bobPeer = PeerId("b".repeat(64))

private fun String.mediaLines(): List<String> =
    lineSequence().filter { it.startsWith("m=") }.map { it.substringBefore(' ') }.toList()

private const val MIC_TRACK_ID = "mic"
private const val SAMPLE_RATE = 48_000
private const val FRAMES_PER_BUFFER = 480
private const val TONE_HZ = 440.0

/** One side of the call: its own native stack, media service, backend, and transport. */
private class MediaPeer(val id: PeerId, scope: CoroutineScope) {
    val native = JvmMediaNative(HeadlessAudioDeviceModule(), MediaConfig())
    val media = DefaultMedia(native, scope)
    private val config = MutableStateFlow(WebRtcBackendConfig())
    val backend = DefaultWebRtcBackend(config, native.engine, networkMonitor = null, mediaTracks = media, iceServerSource = NoOfferedIceServers)
    val transport = DefaultWebRtcTransport(backend)
}

/** Two connected peers; each side's remote stream events are queued in order for the tests to take one at a time. */
private class TwoPeers(val scope: CoroutineScope) {
    val alice = MediaPeer(alicePeer, scope)
    val bob = MediaPeer(bobPeer, scope)
    private val aliceEvents = Channel<WebRtcRemoteStreamEvent>(Channel.UNLIMITED)
    private val remoteEvents = Channel<WebRtcRemoteStreamEvent>(Channel.UNLIMITED)
    private val jobs = mutableListOf<Job>()

    /** The answer to Alice's first offer, kept so a test can deliver it late as a stale answer. */
    val initialAnswer = CompletableDeferred<WebRtcSignal>()

    /** While true, Bob's answers are queued in [heldBobAnswers] instead of reaching Alice. */
    @Volatile
    var holdBobAnswers = false
    val heldBobAnswers = Channel<WebRtcSignal>(Channel.UNLIMITED)

    init {
        jobs += scope.launch(start = CoroutineStart.UNDISPATCHED) {
            bob.backend.remoteStreamEvents.collect { remoteEvents.send(it) }
        }
        jobs += scope.launch(start = CoroutineStart.UNDISPATCHED) {
            alice.backend.remoteStreamEvents.collect { aliceEvents.send(it) }
        }
    }

    suspend fun connect() {
        alice.transport.start(alicePeer)
        bob.transport.start(bobPeer)
        jobs += scope.launch {
            alice.transport.outgoingSignals.map { it.signal }.collect { bob.transport.handleSignal(it) }
        }
        jobs += scope.launch {
            bob.transport.outgoingSignals.map { it.signal }.collect { signal ->
                if (signal.kind == WebRtcSignalKind.ANSWER && !initialAnswer.isCompleted) {
                    initialAnswer.complete(signal)
                }
                if (holdBobAnswers) heldBobAnswers.send(signal) else alice.transport.handleSignal(signal)
            }
        }
        alice.transport.openSession(bobPeer)
        alice.transport.sessionStates.first { it[bobPeer]?.phase == WebRtcSessionPhase.CONNECTED }
        bob.transport.sessionStates.first { it[alicePeer]?.phase == WebRtcSessionPhase.CONNECTED }
    }

    suspend fun nextEvent(): WebRtcRemoteStreamEvent = remoteEvents.receive()

    suspend fun nextAliceEvent(): WebRtcRemoteStreamEvent = aliceEvents.receive()

    suspend fun close() {
        jobs.forEach { it.cancelAndJoin() }
        runCatching { alice.transport.stop() }
        runCatching { bob.transport.stop() }
        alice.media.stop()
        bob.media.stop()
    }
}

/**
 * A synthetic microphone: a custom audio source carrying a continuous 440 Hz tone. Pushing starts only once the
 * receiver has the stream: pushing before the track carries crashed the JVM natively.
 */
private class SyntheticMic(factory: PeerConnectionFactory) {
    private val source = CustomAudioSource()
    val track = JvmAudioTrack(factory.createAudioTrack(MIC_TRACK_ID, source))
    private var pusher: Job? = null

    fun startPushing(scope: CoroutineScope) {
        pusher = scope.launch {
            val buffer = ByteArray(FRAMES_PER_BUFFER * 2)
            val amplitude = 0.3 * Short.MAX_VALUE
            var frame = 0L
            while (isActive) {
                for (i in 0 until FRAMES_PER_BUFFER) {
                    val sample = (sin(2 * PI * TONE_HZ * frame / SAMPLE_RATE) * amplitude).toInt()
                    buffer[2 * i] = sample.toByte()
                    buffer[2 * i + 1] = (sample shr 8).toByte()
                    frame++
                }
                source.pushAudio(buffer, 16, SAMPLE_RATE, 1, FRAMES_PER_BUFFER)
                delay(10.milliseconds)
            }
        }
    }

    suspend fun stopPushing() {
        pusher?.cancelAndJoin()
        pusher = null
    }

    fun dispose() = source.dispose()
}

/** A synthetic video track of the role [trackId], capturing nothing: negotiation alone carries its id. */
private class SyntheticVideo(factory: PeerConnectionFactory, trackId: String) {
    private val source = CustomVideoSource()
    val track = JvmVideoTrack(factory.createVideoTrack(trackId, source), onDispose = {})

    fun dispose() = source.dispose()
}
