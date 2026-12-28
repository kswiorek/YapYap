@file:OptIn(ExperimentalForeignApi::class)

package org.yapyap.media

import WebRTC.RTCCVPixelBuffer
import WebRTC.RTCVideoCapturer
import WebRTC.RTCVideoCapturerDelegateProtocol
import WebRTC.RTCVideoFrame
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.plus
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import platform.CoreVideo.CVPixelBufferGetBaseAddressOfPlane
import platform.CoreVideo.CVPixelBufferGetBytesPerRowOfPlane
import platform.CoreVideo.CVPixelBufferLockBaseAddress
import platform.CoreVideo.CVPixelBufferUnlockBaseAddress
import platform.CoreVideo.kCVPixelFormatType_420YpCbCr8BiPlanarFullRange
import platform.darwin.NSObject
import platform.posix.AF_UNIX
import platform.posix.SOCK_STREAM
import platform.posix.close
import platform.posix.socketpair
import platform.posix.write
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private const val WIDTH = 6
private const val HEIGHT = 4

class BroadcastReaderTest {

    @Test
    fun run_frameThenEnd_deliversThePictureTurnedAsSaid() {
        val luma = ByteArray(WIDTH * HEIGHT) { (it + 1).toByte() }
        val chroma = ByteArray(WIDTH * HEIGHT / 2) { (100 + it).toByte() }

        val received = readAll(header(WIDTH, HEIGHT) + luma + chroma)

        assertEquals(listOf(Received(WIDTH, HEIGHT, 90, luma.toList(), chroma.toList())), received)
    }

    @Test
    fun run_endsWithinAFrame_deliversNothingOfIt() {
        assertTrue(readAll(header(WIDTH, HEIGHT) + ByteArray(5)).isEmpty())
    }

    @Test
    fun run_impossibleSize_isRefused() {
        assertFailsWith<IllegalArgumentException> { readAll(header(1_000_000, HEIGHT)) }
        assertFailsWith<IllegalArgumentException> { readAll(header(WIDTH, 3)) }
    }

    private data class Received(
        val width: Int,
        val height: Int,
        val rotation: Long,
        val luma: List<Byte>,
        val chroma: List<Byte>,
    )

    private class RecordingFrames : NSObject(), RTCVideoCapturerDelegateProtocol {
        val received = mutableListOf<Received>()

        override fun capturer(capturer: RTCVideoCapturer, didCaptureVideoFrame: RTCVideoFrame) {
            val frame = didCaptureVideoFrame
            val buffer = (frame.buffer as RTCCVPixelBuffer).pixelBuffer
            CVPixelBufferLockBaseAddress(buffer, 1u)
            val planes = listOf(0 to frame.height, 1 to frame.height / 2).map { (index, rows) ->
                val base = CVPixelBufferGetBaseAddressOfPlane(buffer, index.convert())!!.reinterpret<ByteVar>()
                val stride = CVPixelBufferGetBytesPerRowOfPlane(buffer, index.convert()).toInt()
                (0 until rows).flatMap { row -> (0 until frame.width).map { base[row * stride + it] } }
            }
            CVPixelBufferUnlockBaseAddress(buffer, 1u)
            received += Received(frame.width, frame.height, frame.rotation, planes[0], planes[1])
        }
    }

    /** What the reader delivers of [bytes], sent by an extension that then went away. */
    private fun readAll(bytes: ByteArray): List<Received> {
        val ends = IntArray(2)
        ends.usePinned { check(socketpair(AF_UNIX, SOCK_STREAM, 0, it.addressOf(0)) == 0) }
        bytes.usePinned { check(write(ends[0], it.addressOf(0), bytes.size.convert()) == bytes.size.toLong()) }
        close(ends[0])
        val frames = RecordingFrames()
        try {
            val still = StillPicture(30.seconds, repeat = null, offerAgain = 1.seconds, TimeSource.Monotonic)
            BroadcastReader(ends[1], frames, still).run()
        } finally {
            close(ends[1])
        }
        return frames.received
    }

    private fun header(width: Int, height: Int): ByteArray =
        listOf(width, height, 90, kCVPixelFormatType_420YpCbCr8BiPlanarFullRange.toInt())
            .flatMap { value -> (0 until 4).map { (value ushr (8 * it)).toByte() } }.toByteArray()
}
