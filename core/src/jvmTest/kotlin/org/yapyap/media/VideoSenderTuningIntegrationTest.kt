package org.yapyap.media

import dev.onvoid.webrtc.PeerConnectionFactory
import dev.onvoid.webrtc.RTCDegradationPreference
import dev.onvoid.webrtc.RTCRtpSender
import dev.onvoid.webrtc.media.video.CustomVideoSource
import dev.onvoid.webrtc.media.video.NativeI420Buffer
import dev.onvoid.webrtc.media.video.VideoFrame
import io.ktor.client.webrtc.*
import io.ktor.client.webrtc.media.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.yapyap.protocol.LocalSourceId
import org.yapyap.protocol.MIN_CALL_VIDEO_SIDE
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.SourceKind
import org.yapyap.transport.webrtc.backend.DefaultWebRtcBackend
import org.yapyap.transport.webrtc.port.MediaTracks
import org.yapyap.transport.webrtc.types.SenderDegradation
import org.yapyap.transport.webrtc.types.SenderEncoding
import org.yapyap.transport.webrtc.types.WebRtcMediaKind
import org.yapyap.transport.webrtc.types.WebRtcRemoteStreamEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Two or three real WebRTC peers in one process, with a synthetic video source. Checks that a video source's
 * [SenderEncoding] reaches the native sender and the negotiation: the codec preference shows in the offer and in the
 * sender's outbound stats, the max bitrate, max frame rate and degradation preference are set on the sender, and an
 * upload budget is split across connections and videos, and given back when one ends or the budget changes. Opt-in: run with `-PintegrationTests=true`
 * (see the test task filter in `core/build.gradle.kts`).
 *
 * Native connections are read through reflection on [DefaultWebRtcBackend]'s private session map: the backend
 * exposes no public path to them.
 */
class VideoSenderTuningIntegrationTest {

    @Test
    fun attachTrack_vp9Preferred_negotiatesVp9() = assertCodecNegotiated(preferred = "video/VP9", expected = "VP9")

    @Test
    fun attachTrack_h264Preferred_negotiatesH264() = assertCodecNegotiated(preferred = "video/H264", expected = "H264")

    @Test
    fun attachTrack_encoding_setsSenderParameters() = mediaCallTest(180.seconds) {
        val encoding = SenderEncoding(
            codecs = listOf("video/VP8"),
            maxBitrateBps = 400_000,
            maxFrameRate = 15,
            maxSize = null,
            keep = SenderDegradation.RESOLUTION,
            budgetBps = null,
        )
        val alice = videoPeer(alicePeer, encoding)
        val bob = videoPeer(bobPeer)
        val camera = camera(alice)
        connect(alice, bob)
        alice.backend.attachTrack(bob.id, alice.media.addLocal(camera.track))

        val parameters = nativeVideoSender(peerConnectionTo(alice.backend, bob.id)).parameters
        val first = parameters.encodings.first()
        assertEquals(400_000, first.maxBitrate, "sender max bitrate")
        assertEquals(15.0, first.maxFramerate, "sender max frame rate")
        assertEquals(
            RTCDegradationPreference.MAINTAIN_RESOLUTION,
            parameters.degradationPreference,
            "sender degradation preference",
        )
    }

    @Test
    fun attachTrack_budgetOverTwoConnections_splitsIt() = mediaCallTest(240.seconds) {
        val encoding = SenderEncoding(
            codecs = listOf("video/VP8"),
            maxBitrateBps = 2_000_000,
            maxFrameRate = 15,
            maxSize = null,
            keep = SenderDegradation.RESOLUTION,
            budgetBps = 1_000_000,
        )
        val alice = videoPeer(alicePeer, encoding)
        val bob = videoPeer(bobPeer)
        val carol = videoPeer(carolPeer)
        val camera = camera(alice)
        connect(alice, bob)
        connect(alice, carol)
        val source = alice.media.addLocal(camera.track)

        alice.backend.attachTrack(bob.id, source)
        assertEquals(1_000_000, maxBitrateOf(alice.backend, bob.id), "one connection takes the whole budget")

        alice.backend.attachTrack(carol.id, source)
        assertEquals(500_000, maxBitrateOf(alice.backend, bob.id), "bob's sender after carol joins")
        assertEquals(500_000, maxBitrateOf(alice.backend, carol.id), "carol's sender after joining")

        alice.backend.detachTrack(carol.id, source)
        assertEquals(1_000_000, maxBitrateOf(alice.backend, bob.id), "bob's sender after carol leaves")
    }

    @Test
    fun attachTrack_limitedViewer_shrinksOnlyTheirPicture() = mediaCallTest(180.seconds) {
        val (alice, bob, carol) = listOf(peer(alicePeer), peer(bobPeer), peer(carolPeer))
        val screen = camera(alice, SourceKind.SCREEN)
        alice.media.setVideoSettings(VideoSettings(screenCodec = VideoCodec.VP8))
        connect(alice, bob)
        connect(alice, carol)
        val format = VideoFormat(VideoSize(FRAME_WIDTH, FRAME_HEIGHT), 30)
        val source = alice.media.addVideo(screen.track, format, VideoContent.DETAIL)
        val limit = VideoLimit(VideoSize(FRAME_WIDTH / 2, FRAME_HEIGHT / 2), maxFrameRate = 5, Bitrate(100_000))
        val limited = limited(alice, source, limit)
        alice.backend.attachTrack(bob.id, source)
        alice.backend.attachTrack(carol.id, limited)
        assertEquals(100_000, maxBitrateOf(alice.backend, carol.id), "carol's max bitrate")
        listOf(bob, carol).forEach { withTimeout(60.seconds) { it.events.receive() } }
        screen.startPushing(scope)

        awaitSent(alice, carol, FRAME_WIDTH / 2, fps = 1.0..7.0)
        awaitSent(alice, bob, FRAME_WIDTH, fps = 15.0..35.0)

        // As the call does when the limit is lifted mid-share.
        alice.media.limited(source, emptySet())
        alice.backend.detachTrack(carol.id, limited)
        alice.backend.attachTrack(carol.id, source)
        awaitSent(alice, carol, FRAME_WIDTH, fps = 15.0..35.0)

        // And back again: the source of its own comes and goes while frames flow.
        val again = limited(alice, source, limit)
        alice.backend.detachTrack(carol.id, source)
        alice.backend.attachTrack(carol.id, again)
        awaitSent(alice, carol, FRAME_WIDTH / 2, fps = 1.0..7.0)
        awaitSent(alice, bob, FRAME_WIDTH, fps = 15.0..35.0)
    }

    @Test
    fun setVideoSettings_budgetWhileSending_splitsItOverEveryVideo() = mediaCallTest(180.seconds) {
        val (alice, bob, carol) = listOf(peer(alicePeer), peer(bobPeer), peer(carolPeer))
        val format = VideoFormat(VideoSize(FRAME_WIDTH, FRAME_HEIGHT), 30)
        val face = alice.media.addVideo(camera(alice).track, format, VideoContent.MOTION)
        val screen = alice.media.addVideo(camera(alice, SourceKind.SCREEN).track, format, VideoContent.DETAIL)
        alice.media.setVideoSettings(VideoSettings(VideoCodec.VP8, VideoCodec.VP8, uploadBudget = Bitrate(600_000)))
        connect(alice, bob)
        connect(alice, carol)
        suspend fun awaitBitrates(toBob: Set<Int>, toCarol: Set<Int>) = awaitUntil("$toBob to bob, $toCarol to carol") {
            maxBitratesOf(alice.backend, bob.id) == toBob && maxBitratesOf(alice.backend, carol.id) == toCarol
        }

        alice.backend.attachTrack(bob.id, face)
        alice.backend.attachTrack(bob.id, screen)
        alice.backend.attachTrack(carol.id, screen)
        awaitBitrates(setOf(200_000), setOf(200_000))

        alice.media.setVideoSettings(VideoSettings(VideoCodec.VP8, VideoCodec.VP8, uploadBudget = Bitrate(300_000)))
        awaitBitrates(setOf(100_000), setOf(100_000))

        alice.media.setVideoSettings(VideoSettings(VideoCodec.VP8, VideoCodec.VP8))
        awaitBitrates(setOf(600_000, 1_000_000), setOf(1_000_000))
    }

    @Test
    fun attachTrack_viewerAsksForNextToNothing_othersKeepTheirPicture() = mediaCallTest(180.seconds) {
        val (alice, bob, carol) = listOf(peer(alicePeer), peer(bobPeer), peer(carolPeer))
        val screen = camera(alice, SourceKind.SCREEN)
        alice.media.setVideoSettings(VideoSettings(screenCodec = VideoCodec.VP8))
        connect(alice, bob)
        connect(alice, carol)
        val source = alice.media.addVideo(screen.track, VideoFormat(null, 30), VideoContent.DETAIL)
        // The least a presence can ask for.
        val least = VideoLimit(VideoSize(MIN_CALL_VIDEO_SIDE, MIN_CALL_VIDEO_SIDE), maxFrameRate = 1, Bitrate(1))
        val limited = limited(alice, source, least)
        alice.backend.attachTrack(bob.id, source)
        alice.backend.attachTrack(carol.id, limited)
        listOf(bob, carol).forEach { withTimeout(60.seconds) { it.events.receive() } }
        screen.startPushing(scope)

        awaitSent(alice, bob, FRAME_WIDTH, fps = 15.0..35.0)
        delay(3.seconds)
        awaitSent(alice, bob, FRAME_WIDTH, fps = 15.0..35.0)

        alice.media.limited(source, emptySet())
        alice.backend.detachTrack(carol.id, limited)
        alice.backend.attachTrack(carol.id, source)
        awaitSent(alice, carol, FRAME_WIDTH, fps = 15.0..35.0)
    }

    @Test
    fun attachTrack_sourceFrameRate_sendsOver60AndOneFrameASecondToWhoAsksForIt() = mediaCallTest(180.seconds) {
        val (alice, bob, carol) = listOf(peer(alicePeer), peer(bobPeer), peer(carolPeer))
        val screen = camera(alice, SourceKind.SCREEN)
        alice.media.setVideoSettings(VideoSettings(screenCodec = VideoCodec.VP8))
        connect(alice, bob)
        connect(alice, carol)
        val source = alice.media.addVideo(screen.track, VideoFormat(null, null), VideoContent.MOTION)
        val limited = limited(alice, source, VideoLimit(maxFrameRate = 1))
        alice.backend.attachTrack(bob.id, source)
        alice.backend.attachTrack(carol.id, limited)
        listOf(bob, carol).forEach { withTimeout(60.seconds) { it.events.receive() } }
        screen.startPushing(scope, interval = 8.milliseconds)

        awaitSent(alice, bob, FRAME_WIDTH, fps = 80.0..130.0)
        awaitSent(alice, carol, FRAME_WIDTH, fps = 0.5..2.0)
    }

    /** [source] held to [limit], once it is open. */
    private suspend fun limited(peer: MediaPeer, source: LocalSourceId, limit: VideoLimit): LocalSourceId {
        awaitUntil("the limited source") { limit in peer.media.limited(source, setOf(limit)) }
        return peer.media.limited(source, setOf(limit)).getValue(limit)
    }

    /** Waits until the video [from] sends to [to] is [width] wide at a frame rate in [fps]. */
    private suspend fun awaitSent(from: MediaPeer, to: MediaPeer, width: Int, fps: ClosedFloatingPointRange<Double>) =
        awaitUntil("$width px at $fps fps to ${to.id}", 60.seconds) {
            val sent = peerConnectionTo(from.backend, to.id).getStatistics()
                .firstOrNull { it.type == "outbound-rtp" }?.props.orEmpty()
            (sent["frameWidth"] as? Number)?.toInt() == width &&
                    (sent["framesPerSecond"] as? Number)?.toDouble()?.let { it in fps } == true
        }

    /**
     * Connects alice to bob with a video source pinned to [preferred], attaches it, and checks the codec the offer
     * names first and the codec the sender's outbound stats report, both as [expected].
     */
    private fun assertCodecNegotiated(preferred: String, expected: String) = mediaCallTest(180.seconds) {
        val encoding = SenderEncoding(
            codecs = listOf(preferred),
            maxBitrateBps = 1_500_000,
            maxFrameRate = 15,
            maxSize = null,
            keep = SenderDegradation.FRAME_RATE,
            budgetBps = null,
        )
        val alice = videoPeer(alicePeer, encoding)
        val bob = videoPeer(bobPeer)
        val camera = camera(alice)
        connect(alice, bob)
        alice.backend.attachTrack(bob.id, alice.media.addLocal(camera.track))

        val added = assertIs<WebRtcRemoteStreamEvent.Added>(withTimeout(60.seconds) { bob.events.receive() })
        assertEquals(WebRtcMediaKind.VIDEO, added.kind)
        camera.startPushing(scope)

        awaitUntil("alice's video reaches bob") {
            alice.backend.stats(bob.id)?.outbound?.any { it.kind == WebRtcMediaKind.VIDEO && it.packetsSent > 0 } == true
        }

        val offer = assertNotNull(peerConnectionTo(bob.backend, alice.id).remoteDescription, "bob has no remote description")
        assertEquals(expected, firstVideoCodecName(offer.sdp), "first video codec in bob's remote description")

        val sentCodec = outboundVideoCodec(peerConnectionTo(alice.backend, bob.id))
        assertEquals("video/$expected".lowercase(), sentCodec.lowercase(), "alice's outbound-rtp codec")
    }

    /** A peer whose video sources are all pinned to [encoding] (null: none). */
    private suspend fun MediaCall.videoPeer(id: PeerId, encoding: SenderEncoding? = null): MediaPeer =
        peer(id) { PinnedEncodingTracks(it, encoding) }

    private fun MediaCall.camera(peer: MediaPeer, role: SourceKind = SourceKind.CAMERA): SyntheticCamera =
        SyntheticCamera(peer.native.factory, role).also {
            stopBeforePeersClose { it.stopPushing() }
            closeAfterPeers { it.dispose() }
        }
}

private const val FRAME_WIDTH = 320
private const val FRAME_HEIGHT = 180

/** The media service with the encoding of every video source pinned to [encoding] (null: none), for the test. */
private class PinnedEncodingTracks(
    private val media: DefaultMedia,
    private val encoding: SenderEncoding?,
) : MediaTracks by media {
    override fun encoding(source: LocalSourceId): SenderEncoding? = encoding
}

/**
 * A synthetic camera: a custom video source with moving frames pushed while [startPushing] runs. Pushing starts only
 * once the receiver has the stream, as the audio test does: pushing before the track carries crashed the JVM.
 */
private class SyntheticCamera(factory: PeerConnectionFactory, role: SourceKind) {
    private val source = CustomVideoSource()
    private val nativeTrack = factory.createVideoTrack(role.trackId, source)
    val track = JvmVideoTrack(nativeTrack, onDispose = {})
    private var pusher: Job? = null

    fun startPushing(scope: CoroutineScope, interval: Duration = 33.milliseconds) {
        pusher = scope.launch {
            var frameNumber = 0
            while (isActive) {
                val buffer = NativeI420Buffer.allocate(FRAME_WIDTH, FRAME_HEIGHT)
                fillMovingGradient(buffer, frameNumber++)
                val frame = VideoFrame(buffer, System.nanoTime())
                source.pushFrame(frame)
                frame.release()
                delay(interval)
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

/** The session [backend] holds toward [peer], read from its private session map. */
private fun sessionTo(backend: DefaultWebRtcBackend, peer: PeerId): Any {
    val sessionsField = DefaultWebRtcBackend::class.java.getDeclaredField("sessions")
    sessionsField.isAccessible = true
    val sessions = (sessionsField.get(backend) as StateFlow<*>).value as Map<*, *>
    return assertNotNull(sessions[peer], "no session to $peer")
}

/** The native connection [backend] holds toward [peer]. */
private fun peerConnectionTo(backend: DefaultWebRtcBackend, peer: PeerId): WebRtcPeerConnection {
    val session = sessionTo(backend, peer)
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
 * The max bitrates of every video [backend] has a sender for toward [peer]. Read under the session's lock: libwebrtc
 * refuses the backend's change when somebody else reads the parameters in the middle of it.
 */
private suspend fun maxBitratesOf(backend: DefaultWebRtcBackend, peer: PeerId): Set<Int?> {
    val session = sessionTo(backend, peer)
    val lockField = session.javaClass.getDeclaredField("signalMutex")
    lockField.isAccessible = true
    return (lockField.get(session) as Mutex).withLock {
        peerConnectionTo(backend, peer).getNative().transceivers.map { it.sender.parameters.encodings.first().maxBitrate }.toSet()
    }
}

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
