@file:OptIn(ExperimentalForeignApi::class)

package org.yapyap.media

import WebRTC.RTCMutableI420Buffer
import WebRTC.RTCPeerConnectionFactory
import WebRTC.RTCPeerConnectionFactoryOptions
import WebRTC.RTCRtpCodecParameters
import WebRTC.RTCRtpEncodingParameters
import WebRTC.RTCVideoCapturer
import WebRTC.RTCVideoFrame
import WebRTC.RTCVideoSource
import io.ktor.client.webrtc.IosWebRtcEngine
import io.ktor.client.webrtc.TrackEvent
import io.ktor.client.webrtc.WebRtcConnectionConfig
import io.ktor.client.webrtc.WebRtcMedia
import io.ktor.client.webrtc.getNative
import io.ktor.client.webrtc.media.IosVideoTrack
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.convert
import kotlinx.cinterop.plus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.yapyap.protocol.envelopes.MediaSize
import org.yapyap.protocol.envelopes.VideoLimit
import org.yapyap.transport.webrtc.backend.addTrackOnOwnTransceiver
import org.yapyap.transport.webrtc.backend.receiverMid
import org.yapyap.transport.webrtc.backend.tuneSender
import org.yapyap.transport.webrtc.types.SenderDegradation
import org.yapyap.transport.webrtc.types.SenderEncoding
import platform.Foundation.NSProcessInfo
import platform.posix.memset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private const val WIDTH = 640
private const val HEIGHT = 360

/** Libwebrtc's own video path on iOS, with made-up pictures: the upper half dark, the lower half light. */
class IosVideoTest {

    @Test
    fun addVideoSink_turnedFrame_isHandedOverUpright() = runBlocking<Unit> {
        val native = IosMediaNative(MediaConfig())
        val (source, track) = videoTrack(native)
        val shown = CompletableDeferred<Shown>()
        val remove = native.addVideoSink(track) { shown.complete(Shown.of(it)) }

        source.show(rotation = 90)

        val frame = withTimeout(5.seconds) { shown.await() }
        assertEquals(HEIGHT to WIDTH, frame.width to frame.height)
        // A quarter turn clockwise takes the top to the right.
        assertTrue(frame.lightness(0.75, 0.5) < 80, "right: ${frame.lightness(0.75, 0.5)}")
        assertTrue(frame.lightness(0.25, 0.5) > 170, "left: ${frame.lightness(0.25, 0.5)}")
        remove()
        native.close()
    }

    @Test
    fun limitedTrack_smallerSize_shrinksItsOwnFramesOnly() = runBlocking<Unit> {
        val native = IosMediaNative(MediaConfig())
        val (source, track) = videoTrack(native)
        val limited = native.limitedTrack(track, VideoContent.MOTION, VideoLimit(maxSize = MediaSize(320, 180)))
        val full = CompletableDeferred<Shown>()
        val small = CompletableDeferred<Shown>()
        val removeFull = native.addVideoSink(track) { full.complete(Shown.of(it)) }
        val removeSmall = native.addVideoSink(limited) { small.complete(Shown.of(it)) }

        source.show(rotation = 0)

        val shrunk = withTimeout(5.seconds) { small.await() }
        assertEquals(320 to 180, shrunk.width to shrunk.height)
        assertTrue(shrunk.lightness(0.5, 0.25) < 80 && shrunk.lightness(0.5, 0.75) > 170, "Not the picture captured")
        val whole = withTimeout(5.seconds) { full.await() }
        assertEquals(WIDTH to HEIGHT, whole.width to whole.height)
        removeSmall()
        removeFull()
        limited.close()
        native.close()
    }

    @Test
    fun videoTrack_betweenTwoConnections_arrivesAsTuned() = runBlocking<Unit> {
        val native = IosMediaNative(MediaConfig())
        // The two meet on the loopback, whatever the simulator's network allows.
        factoryOf(native).setOptions(RTCPeerConnectionFactoryOptions().apply { ignoreLoopbackNetworkAdapter = false })
        val (source, track) = videoTrack(native)
        val alice = native.engine.createPeerConnection(WebRtcConnectionConfig())
        val bob = native.engine.createPeerConnection(WebRtcConnectionConfig())
        val arrival = async(Dispatchers.Default, CoroutineStart.UNDISPATCHED) {
            bob.trackEvents.filterIsInstance<TrackEvent.Add>().first().track as WebRtcMedia.VideoTrack
        }
        val sender = assertNotNull(addTrackOnOwnTransceiver(alice, track))
        val encoding = SenderEncoding(
            codecs = listOf("video/VP9"),
            maxBitrateBps = 900_000,
            maxFrameRate = 24,
            keep = SenderDegradation.RESOLUTION,
        )
        tuneSender(native.engine, alice, sender, encoding, maxBitrateBps = 700_000, preferCodecs = true)

        // Each description carries its side's candidates.
        withTimeout(20.seconds) {
            alice.setLocalDescription(alice.createOffer())
            alice.awaitIceGatheringComplete()
            bob.setRemoteDescription(assertNotNull(alice.localDescription))
            bob.setLocalDescription(bob.createAnswer())
            bob.awaitIceGatheringComplete()
            alice.setRemoteDescription(assertNotNull(bob.localDescription))
        }
        val pictures = launch(Dispatchers.Default) {
            while (isActive) {
                source.show(rotation = 0)
                delay(40.milliseconds)
            }
        }
        val received = withTimeout(10.seconds) { arrival.await() }
        val shown = CompletableDeferred<Shown>()
        val remove = native.addVideoSink(received) { shown.complete(Shown.of(it)) }
        val frame = withTimeoutOrNull(20.seconds) { shown.await() }
        assertNotNull(frame, "No picture; the connection is ${bob.state.value}")

        assertTrue(frame.lightness(0.5, 0.25) < 80 && frame.lightness(0.5, 0.75) > 170, "Not the picture sent")
        assertNotNull(receiverMid(bob, received.id))
        val parameters = sender.getNative().parameters
        val first = parameters.encodings.first() as RTCRtpEncodingParameters
        assertEquals(700_000 to 24, first.maxBitrateBps?.intValue to first.maxFramerate?.intValue)
        assertEquals("VP9", (parameters.codecs.first() as RTCRtpCodecParameters).name)

        remove()
        pictures.cancelAndJoin()
        alice.close()
        bob.close()
        native.close()
    }

    private fun factoryOf(native: IosMediaNative): RTCPeerConnectionFactory =
        assertNotNull((native.engine as IosWebRtcEngine).config.rtcFactory)

    private fun videoTrack(native: IosMediaNative): Pair<RTCVideoSource, WebRtcMedia.VideoTrack> {
        val factory = factoryOf(native)
        val source = factory.videoSource()
        return source to IosVideoTrack(factory.videoTrackWithSource(source, trackId = "camera"))
    }

    private fun RTCVideoSource.show(rotation: Long) {
        val picture = RTCMutableI420Buffer(WIDTH, HEIGHT)
        val half = picture.strideY * (HEIGHT / 2)
        memset(picture.mutableDataY, 40, half.convert())
        for (row in HEIGHT / 2 until HEIGHT) {
            memset(picture.mutableDataY + (row * picture.strideY).toLong(), 210, WIDTH.convert())
        }
        memset(picture.mutableDataU, 128, (picture.strideU * picture.chromaHeight).convert())
        memset(picture.mutableDataV, 128, (picture.strideV * picture.chromaHeight).convert())
        val now = (NSProcessInfo.processInfo.systemUptime * 1_000_000_000).toLong()
        capturer(RTCVideoCapturer(delegate = this), didCaptureVideoFrame = RTCVideoFrame(picture, rotation, now))
    }

    private class Shown(val width: Int, val height: Int, private val bgra: ByteArray) {
        /** The green of the pixel at this part of the width and height, 0 to 255. */
        fun lightness(x: Double, y: Double): Int =
            bgra[((height * y).toInt() * width + (width * x).toInt()) * 4 + 1].toInt() and 0xFF

        companion object {
            fun of(frame: VideoFrame) =
                Shown(frame.width, frame.height, ByteArray(frame.width * frame.height * 4).also(frame::writeBgra))
        }
    }
}
