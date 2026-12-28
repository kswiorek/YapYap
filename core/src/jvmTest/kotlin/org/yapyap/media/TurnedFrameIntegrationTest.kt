package org.yapyap.media

import dev.onvoid.webrtc.media.audio.HeadlessAudioDeviceModule
import dev.onvoid.webrtc.media.video.CustomVideoSource
import dev.onvoid.webrtc.media.video.NativeI420Buffer
import io.ktor.client.webrtc.media.*
import org.yapyap.protocol.envelopes.MediaSize
import org.yapyap.protocol.envelopes.SourceKind
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import dev.onvoid.webrtc.media.video.VideoFrame as NativeFrame

/**
 * A frame through the real library, as a phone sends it: lying on its side with the turn noted. Opt-in:
 * `-PintegrationTests=true`.
 */
class TurnedFrameIntegrationTest {

    @Test
    fun addVideoSink_frameWithATurnNoted_isReadUpright() {
        val native = JvmMediaNative(HeadlessAudioDeviceModule(), MediaConfig())
        val source = CustomVideoSource()
        val track = JvmVideoTrack(native.factory.createVideoTrack(SourceKind.CAMERA.trackId, source), onDispose = {})
        val read = CompletableFuture<Pair<MediaSize, List<Boolean>>>()
        val stop = native.addVideoSink(track) { frame ->
            val pixels = ByteArray(frame.width * frame.height * 4)
            frame.writeBgra(pixels)
            // The middle of the top row and of the bottom one: light or dark.
            val lit = listOf(0, frame.height - 1).map { row -> pixels[(row * frame.width + frame.width / 2) * 4 + 1] < 0 }
            read.complete(MediaSize(frame.width, frame.height) to lit)
        }
        try {
            source.pushFrame(NativeFrame(leftHalfLit(), 90, 1_000_000L))

            assertEquals(MediaSize(180, 320) to listOf(true, false), read.get(10, TimeUnit.SECONDS))
        } finally {
            stop()
            track.close()
            source.dispose()
            native.close()
        }
    }

    /** Its left half ends up on top when turned a quarter clockwise. */
    private fun leftHalfLit(): NativeI420Buffer = NativeI420Buffer.allocate(320, 180).apply {
        for (row in 0 until height) for (x in 0 until width) {
            dataY.put(row * strideY + x, (if (x < width / 2) 235 else 16).toByte())
        }
        fill(dataU, strideU * ((height + 1) / 2))
        fill(dataV, strideV * ((height + 1) / 2))
    }

    private fun fill(plane: ByteBuffer, size: Int) = repeat(size) { plane.put(it, 128.toByte()) }
}
