package org.yapyap.media

import dev.onvoid.webrtc.PeerConnectionFactory
import dev.onvoid.webrtc.RTCDegradationPreference
import dev.onvoid.webrtc.RTCRtpSender
import dev.onvoid.webrtc.media.audio.HeadlessAudioDeviceModule
import dev.onvoid.webrtc.media.video.CustomVideoSource
import dev.onvoid.webrtc.media.video.NativeI420Buffer
import dev.onvoid.webrtc.media.video.VideoFrame
import io.ktor.client.webrtc.*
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.yapyap.protocol.LocalSourceId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.SourceKind
import org.yapyap.testfixtures.NoOfferedIceServers
import org.yapyap.transport.webrtc.backend.DefaultWebRtcBackend
import org.yapyap.transport.webrtc.backend.WebRtcBackendConfig
import org.yapyap.transport.webrtc.port.MediaTracks
import org.yapyap.transport.webrtc.transport.DefaultWebRtcTransport
import org.yapyap.transport.webrtc.types.SenderDegradation
import org.yapyap.transport.webrtc.types.SenderEncoding
import org.yapyap.transport.webrtc.types.WebRtcMediaKind
import org.yapyap.transport.webrtc.types.WebRtcRemoteStreamEvent
import org.yapyap.transport.webrtc.types.WebRtcSessionPhase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Two or three real WebRTC peers in one process, with a synthetic video source. Checks that a video source's
 * [SenderEncoding] reaches the native sender and the negotiation: the codec preference shows in the offer and in the
 * sender's outbound stats, the max bitrate, max frame rate and degradation preference are set on the sender, and an
 * upload budget is split across connections and given back when one ends. Opt-in: run with `-PintegrationTests=true`
 * (see the test task filter in `core/build.gradle.kts`).
 *
 * Native connections are read through reflection on [DefaultWebRtcBackend]'s private session map: the backend
 * exposes no public path to them.
 */
class VideoSenderTuningIntegrationTest {

    @Test
    fun attachTrack_vp9Preferred_negotiatesVp9() = runBlocking<Unit> {
        withTimeout(180.seconds) {
            assertCodecNegotiated(preferred = "video/VP9", expected = "VP9")
        }
    }

    @Test
    fun attachTrack_h264Preferred_negotiatesH264() = runBlocking<Unit> {
        withTimeout(180.seconds) {
            assertCodecNegotiated(preferred = "video/H264", expected = "H264")
        }
    }

    @Test
    fun attachTrack_encoding_setsSenderParameters() = runBlocking<Unit> {
        withTimeout(180.seconds) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val encoding = SenderEncoding(
                codecs = listOf("video/VP8"),
                maxBitrateBps = 400_000,
                maxFrameRate = 15,
                maxSize = null,
                keep = SenderDegradation.RESOLUTION,
                budgetBps = null,
            )
            val alice = VideoPeer(alicePeer, scope, encoding)
            val bob = VideoPeer(bobPeer, scope, encoding = null)
            val mesh = VideoMesh(scope, listOf(alice, bob))
            val camera = SyntheticCamera(alice.native.factory)
            try {
                mesh.start()
                mesh.connect(alice, bob)
                val source = alice.media.addLocal(camera.track)
                alice.backend.attachTrack(bobPeer, source)

                val sender = nativeVideoSender(peerConnectionTo(alice.backend, bobPeer))
                val parameters = sender.parameters
                val first = parameters.encodings.first()
                assertEquals(400_000, first.maxBitrate, "sender max bitrate")
                assertEquals(15.0, first.maxFramerate, "sender max frame rate")
                assertEquals(
                    RTCDegradationPreference.MAINTAIN_RESOLUTION,
                    parameters.degradationPreference,
                    "sender degradation preference",
                )
            } finally {
                withContext(NonCancellable) {
                    mesh.close()
                    camera.dispose()
                    scope.cancel()
                }
            }
        }
    }

    @Test
    fun attachTrack_budgetOverTwoConnections_splitsIt() = runBlocking<Unit> {
        withTimeout(240.seconds) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val encoding = SenderEncoding(
                codecs = listOf("video/VP8"),
                maxBitrateBps = 2_000_000,
                maxFrameRate = 15,
                maxSize = null,
                keep = SenderDegradation.RESOLUTION,
                budgetBps = 1_000_000,
            )
            val alice = VideoPeer(alicePeer, scope, encoding)
            val bob = VideoPeer(bobPeer, scope, encoding = null)
            val carol = VideoPeer(carolPeer, scope, encoding = null)
            val mesh = VideoMesh(scope, listOf(alice, bob, carol))
            val camera = SyntheticCamera(alice.native.factory)
            try {
                mesh.start()
                mesh.connect(alice, bob)
                mesh.connect(alice, carol)
                val source = alice.media.addLocal(camera.track)

                alice.backend.attachTrack(bobPeer, source)
                assertEquals(1_000_000, maxBitrateOf(alice.backend, bobPeer), "one connection takes the whole budget")

                alice.backend.attachTrack(carolPeer, source)
                assertEquals(500_000, maxBitrateOf(alice.backend, bobPeer), "bob's sender after carol joins")
                assertEquals(500_000, maxBitrateOf(alice.backend, carolPeer), "carol's sender after joining")

                alice.backend.detachTrack(carolPeer, source)
                assertEquals(1_000_000, maxBitrateOf(alice.backend, bobPeer), "bob's sender after carol leaves")
            } finally {
                withContext(NonCancellable) {
                    mesh.close()
                    camera.dispose()
                    scope.cancel()
                }
            }
        }
    }

    @Test
    fun attachTrack_limitedViewer_shrinksOnlyTheirPicture() = runBlocking<Unit> {
        withTimeout(180.seconds) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val alice = VideoPeer(alicePeer, scope, encoding = null)
            val bob = VideoPeer(bobPeer, scope, encoding = null)
            val carol = VideoPeer(carolPeer, scope, encoding = null)
            val mesh = VideoMesh(scope, listOf(alice, bob, carol))
            val screen = SyntheticCamera(alice.native.factory, SourceKind.SCREEN)
            alice.media.setVideoSettings(VideoSettings(screenCodec = VideoCodec.VP8))
            try {
                mesh.start()
                mesh.connect(alice, bob)
                mesh.connect(alice, carol)
                val format = VideoFormat(VideoSize(FRAME_WIDTH, FRAME_HEIGHT), 30)
                val source = alice.media.addVideo(screen.track, format, VideoContent.DETAIL)
                val limit = StreamLimit(VideoSize(FRAME_WIDTH / 2, FRAME_HEIGHT / 2), maxFrameRate = 5, Bitrate(100_000))
                val limited = alice.limited(source, limit)
                alice.backend.attachTrack(bobPeer, source)
                alice.backend.attachTrack(carolPeer, limited)
                assertEquals(100_000, maxBitrateOf(alice.backend, carolPeer), "carol's max bitrate")
                repeat(2) { withTimeout(60.seconds) { mesh.remoteEvents.receive() } }
                screen.startPushing(scope)

                awaitSent(alice, carolPeer, FRAME_WIDTH / 2, fps = 1.0..7.0)
                awaitSent(alice, bobPeer, FRAME_WIDTH, fps = 15.0..35.0)

                // As the call does when the limit is lifted mid-share.
                alice.media.limited(source, emptySet())
                alice.backend.detachTrack(carolPeer, limited)
                alice.backend.attachTrack(carolPeer, source)
                awaitSent(alice, carolPeer, FRAME_WIDTH, fps = 15.0..35.0)

                // And back again: the source of its own comes and goes while frames flow.
                val again = alice.limited(source, limit)
                alice.backend.detachTrack(carolPeer, source)
                alice.backend.attachTrack(carolPeer, again)
                awaitSent(alice, carolPeer, FRAME_WIDTH / 2, fps = 1.0..7.0)
                awaitSent(alice, bobPeer, FRAME_WIDTH, fps = 15.0..35.0)
            } finally {
                withContext(NonCancellable) {
                    screen.stopPushing()
                    mesh.close()
                    screen.dispose()
                    scope.cancel()
                }
            }
        }
    }

    /** Waits until the video [from] sends to [to] is [width] wide at a frame rate in [fps]. */
    private suspend fun awaitSent(from: VideoPeer, to: PeerId, width: Int, fps: ClosedFloatingPointRange<Double>) {
        var last = ""
        awaitUntil({ "$width px at $fps fps to $to, last $last" }) {
            val sent = peerConnectionTo(from.backend, to).getStatistics()
                .firstOrNull { it.type == "outbound-rtp" }?.props.orEmpty()
            last = "${sent["frameWidth"]} px at ${sent["framesPerSecond"]} fps"
            (sent["frameWidth"] as? Number)?.toInt() == width &&
                    (sent["framesPerSecond"] as? Number)?.toDouble()?.let { it in fps } == true
        }
    }

    /**
     * Connects alice to bob with a video source pinned to [preferred], attaches it, and checks the codec the offer
     * names first and the codec the sender's outbound stats report, both as [expected].
     */
    private suspend fun assertCodecNegotiated(preferred: String, expected: String) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val encoding = SenderEncoding(
            codecs = listOf(preferred),
            maxBitrateBps = 1_500_000,
            maxFrameRate = 15,
            maxSize = null,
            keep = SenderDegradation.FRAME_RATE,
            budgetBps = null,
        )
        val alice = VideoPeer(alicePeer, scope, encoding)
        val bob = VideoPeer(bobPeer, scope, encoding = null)
        val mesh = VideoMesh(scope, listOf(alice, bob))
        val camera = SyntheticCamera(alice.native.factory)
        try {
            mesh.start()
            mesh.connect(alice, bob)
            val source = alice.media.addLocal(camera.track)
            alice.backend.attachTrack(bobPeer, source)

            val (receiver, event) = withTimeout(60.seconds) { mesh.remoteEvents.receive() }
            assertEquals(bobPeer, receiver)
            val added = assertIs<WebRtcRemoteStreamEvent.Added>(event)
            assertEquals(WebRtcMediaKind.VIDEO, added.kind)
            camera.startPushing(scope)

            awaitUntil("alice's video reaches bob") {
                alice.backend.stats(bobPeer)?.outbound?.any {
                    it.kind == WebRtcMediaKind.VIDEO && it.packetsSent > 0
                } == true
            }

            val offer = assertNotNull(peerConnectionTo(bob.backend, alicePeer).remoteDescription, "bob has no remote description")
            assertEquals(expected, firstVideoCodecName(offer.sdp), "first video codec in bob's remote description")

            val sentCodec = outboundVideoCodec(peerConnectionTo(alice.backend, bobPeer))
            assertEquals("video/$expected".lowercase(), sentCodec.lowercase(), "alice's outbound-rtp codec")
        } finally {
            withContext(NonCancellable) {
                camera.stopPushing()
                mesh.close()
                camera.dispose()
                scope.cancel()
            }
        }
    }
}

private val alicePeer = PeerId("a".repeat(64))
private val bobPeer = PeerId("b".repeat(64))
private val carolPeer = PeerId("c".repeat(64))

private const val FRAME_WIDTH = 320
private const val FRAME_HEIGHT = 180

/** The media service with the encoding of every video source pinned to [encoding], for the test. */
private class PinnedEncodingTracks(
    private val media: DefaultMedia,
    private val encoding: SenderEncoding,
) : MediaTracks by media {
    override fun encoding(source: LocalSourceId): SenderEncoding? = encoding
}

/** One side of a call: its own native stack, media service, backend and transport. */
private class VideoPeer(val id: PeerId, scope: CoroutineScope, encoding: SenderEncoding?) {
    val native = JvmMediaNative(HeadlessAudioDeviceModule(), MediaConfig())
    val media = DefaultMedia(native, scope)
    private val config = MutableStateFlow(WebRtcBackendConfig())
    val backend = DefaultWebRtcBackend(
        config,
        native.engine,
        networkMonitor = null,
        mediaTracks = if (encoding == null) media else PinnedEncodingTracks(media, encoding),
        iceServerSource = NoOfferedIceServers,
    )
    val transport = DefaultWebRtcTransport(backend)

    /** [source] held to [limit], once it is open. */
    suspend fun limited(source: LocalSourceId, limit: StreamLimit): LocalSourceId {
        awaitUntil("the limited source") { limit in media.limited(source, setOf(limit)) }
        return media.limited(source, setOf(limit)).getValue(limit)
    }
}

/**
 * Peers wired to each other in memory: every outgoing signal goes to the peer it targets. Remote stream events of
 * every peer land in [remoteEvents] as (receiving peer, event).
 */
private class VideoMesh(private val scope: CoroutineScope, private val peers: List<VideoPeer>) {
    private val jobs = mutableListOf<Job>()
    val remoteEvents = Channel<Pair<PeerId, WebRtcRemoteStreamEvent>>(Channel.UNLIMITED)

    suspend fun start() {
        for (peer in peers) {
            peer.transport.start(peer.id)
            jobs += scope.launch(start = CoroutineStart.UNDISPATCHED) {
                peer.backend.remoteStreamEvents.collect { remoteEvents.send(peer.id to it) }
            }
            jobs += scope.launch(start = CoroutineStart.UNDISPATCHED) {
                peer.transport.outgoingSignals.map { it.signal }.collect { signal ->
                    peers.first { it.id == signal.target }.transport.handleSignal(signal)
                }
            }
        }
    }

    suspend fun connect(from: VideoPeer, to: VideoPeer) {
        from.transport.openSession(to.id)
        from.transport.sessionStates.first { it[to.id]?.phase == WebRtcSessionPhase.CONNECTED }
        to.transport.sessionStates.first { it[from.id]?.phase == WebRtcSessionPhase.CONNECTED }
    }

    suspend fun close() {
        jobs.forEach { it.cancelAndJoin() }
        for (peer in peers) {
            runCatching { peer.transport.stop() }
            peer.media.stop()
        }
    }
}

/**
 * A synthetic camera: a custom video source with moving frames pushed while [startPushing] runs. Pushing starts only
 * once the receiver has the stream, as the audio test does: pushing before the track carries crashed the JVM.
 */
private class SyntheticCamera(factory: PeerConnectionFactory, role: SourceKind = SourceKind.CAMERA) {
    private val source = CustomVideoSource()
    private val nativeTrack = factory.createVideoTrack(role.trackId, source)
    val track = JvmVideoTrack(nativeTrack, onDispose = {})
    private var pusher: Job? = null

    fun startPushing(scope: CoroutineScope) {
        pusher = scope.launch {
            var frameNumber = 0
            while (isActive) {
                val buffer = NativeI420Buffer.allocate(FRAME_WIDTH, FRAME_HEIGHT)
                fillMovingGradient(buffer, frameNumber++)
                val frame = VideoFrame(buffer, System.nanoTime())
                source.pushFrame(frame)
                frame.release()
                delay(33.milliseconds)
            }
        }
    }

    suspend fun stopPushing() {
        pusher?.cancelAndJoin()
        pusher = null
    }

    /** Disposes the source only, as the audio test does: disposing the track while a native sender may still hold it fails. */
    fun dispose() = source.dispose()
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

/** The native connection [backend] holds toward [peer], read from its private session map. */
private fun peerConnectionTo(backend: DefaultWebRtcBackend, peer: PeerId): WebRtcPeerConnection {
    val sessionsField = DefaultWebRtcBackend::class.java.getDeclaredField("sessions")
    sessionsField.isAccessible = true
    val sessions = (sessionsField.get(backend) as StateFlow<*>).value as Map<*, *>
    val session = assertNotNull(sessions[peer], "no session to $peer")
    val connectionField = session.javaClass.getDeclaredField("peerConnection")
    connectionField.isAccessible = true
    return connectionField.get(session) as WebRtcPeerConnection
}

/**
 * The native sender of the one video track on [connection]: alice's connections carry only that track, so there is
 * exactly one transceiver. Its track is not read here, since a track wrapper that is never disposed keeps the native
 * track alive past the test.
 */
private fun nativeVideoSender(connection: WebRtcPeerConnection): RTCRtpSender =
    connection.getNative().transceivers.single().sender

private fun maxBitrateOf(backend: DefaultWebRtcBackend, peer: PeerId): Int? =
    nativeVideoSender(peerConnectionTo(backend, peer)).parameters.encodings.first().maxBitrate

/**
 * The codec name (`VP9`, `H264`) of the first payload type on the `m=video` line of [sdp], through its `a=rtpmap`
 * line.
 */
private fun firstVideoCodecName(sdp: String): String {
    val lines = sdp.lines()
    val mLine = assertNotNull(lines.firstOrNull { it.startsWith("m=video ") }, "no m=video line in the offer")
    val payloadType = mLine.split(" ")[3]
    val rtpmap = assertNotNull(
        lines.firstOrNull { it.startsWith("a=rtpmap:$payloadType ") },
        "no a=rtpmap line for payload $payloadType",
    )
    println("VideoSenderTuningIntegrationTest: m=video line: $mLine; $rtpmap")
    return rtpmap.substringAfter(" ").substringBefore("/")
}

/** The mime type of the codec the outbound-rtp stats of [connection] name for its video. */
private suspend fun outboundVideoCodec(connection: WebRtcPeerConnection): String {
    val stats = connection.getStatistics()
    val outbound = assertNotNull(stats.firstOrNull { it.type == "outbound-rtp" }, "no outbound-rtp stats")
    val codecId = assertNotNull(outbound.props["codecId"] as? String, "outbound-rtp has no codecId")
    val codec = assertNotNull(stats.firstOrNull { it.id == codecId }, "no codec stats for $codecId")
    val mimeType = assertNotNull(codec.props["mimeType"] as? String, "codec stats have no mimeType")
    println("VideoSenderTuningIntegrationTest: outbound-rtp codec $codecId: $mimeType")
    return mimeType
}

/** Polls [check] every 100 ms; fails with [what] when it is still false after [timeout]. */
private suspend fun awaitUntil(what: String, timeout: Duration = 60.seconds, check: suspend () -> Boolean) =
    awaitUntil({ what }, timeout, check)

private suspend fun awaitUntil(what: () -> String, timeout: Duration = 60.seconds, check: suspend () -> Boolean) {
    val settled = withTimeoutOrNull(timeout) {
        while (!check()) delay(100.milliseconds)
        true
    }
    assertTrue(settled == true, "timed out waiting for: ${what()}")
}
