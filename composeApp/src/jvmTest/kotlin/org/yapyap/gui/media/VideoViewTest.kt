package org.yapyap.gui.media

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import org.jetbrains.skia.Bitmap
import org.yapyap.media.VideoFrame
import org.yapyap.media.VideoSubscription
import org.yapyap.protocol.LocalSourceId
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

class VideoViewTest {

    private class Shade(private val shade: Int) : VideoFrame {
        override val width = 8
        override val height = 8

        override fun writeBgra(into: ByteArray) {
            for (i in 0 until width * height) {
                into.fill(shade.toByte(), 4 * i, 4 * i + 3)
                into[4 * i + 3] = -1
            }
        }
    }

    /** The pictures drawn for [count] frames, each of its own colour and sent from a thread as the media stack's. */
    private fun distinctRenders(count: Int, mirrored: Boolean, cropped: Boolean): Int {
        var send: ((VideoFrame) -> Unit)? = null
        var closed = false
        val show: ShowVideo = { _, frames ->
            send = frames
            object : VideoSubscription {
                override fun close() {
                    closed = true
                }
            }
        }
        val video = Video.Local(LocalSourceId(Uuid.random()))
        val scene = ImageComposeScene(40, 20) { VideoView(video, show, mirrored, Modifier.fillMaxSize(), cropped) }
        var time = 0L
        fun draw(): Int {
            time += 20_000_000
            val picture = Bitmap.makeFromImage(scene.render(time))
            return assertNotNull(picture.readPixels()).contentHashCode()
        }
        val renders = mutableSetOf(draw())
        val frames = assertNotNull(send)
        for (n in 1..count) {
            thread { frames(Shade(n * 37)) }.join()
            // A new frame is taken in by one render and may be drawn only by a later one.
            var picture = draw()
            var more = 3
            while (picture in renders && more-- > 0) picture = draw()
            renders += picture
        }
        scene.close()
        assertTrue(closed, "the frames go on after the view is gone")
        return renders.size - 1 // without the picture before the first frame
    }

    @Test
    fun videoView_framesKeepComing_drawsEachNewOne() {
        for (mirrored in listOf(false, true)) {
            for (cropped in listOf(false, true)) {
                assertEquals(6, distinctRenders(6, mirrored, cropped), "mirrored=$mirrored cropped=$cropped")
            }
        }
    }
}
