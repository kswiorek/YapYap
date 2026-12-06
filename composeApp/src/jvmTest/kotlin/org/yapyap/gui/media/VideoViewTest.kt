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
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

class VideoViewTest {

    /** Frames of one solid colour each, a different one every time, from a thread of their own as the media stack's. */
    private class ChangingFrames : ShowVideo {
        @Volatile
        private var running = true

        override fun invoke(video: Video, frames: (VideoFrame) -> Unit): VideoSubscription {
            thread(isDaemon = true) {
                var n = 0
                while (running) {
                    val shade = (n++ * 37 % 256).toByte()
                    frames(object : VideoFrame {
                        override val width = 8
                        override val height = 8

                        override fun writeBgra(into: ByteArray) {
                            for (i in 0 until width * height) {
                                into[4 * i] = shade
                                into[4 * i + 1] = shade
                                into[4 * i + 2] = shade
                                into[4 * i + 3] = -1
                            }
                        }
                    })
                    Thread.sleep(10)
                }
            }
            return object : VideoSubscription {
                override fun close() {
                    running = false
                }
            }
        }
    }

    private fun distinctRenders(mirrored: Boolean, cropped: Boolean): Int {
        val video = Video.Local(LocalSourceId(Uuid.random()))
        val scene = ImageComposeScene(40, 20) {
            VideoView(video, ChangingFrames(), mirrored, Modifier.fillMaxSize(), cropped)
        }
        val renders = mutableSetOf<Int>()
        val start = System.nanoTime()
        repeat(30) {
            renders += Bitmap.makeFromImage(scene.render(System.nanoTime() - start)).readPixels()!!.contentHashCode()
            Thread.sleep(20)
        }
        scene.close()
        return renders.size
    }

    @Test
    fun videoView_framesKeepComing_drawsEachNewOne() {
        for (mirrored in listOf(false, true)) {
            for (cropped in listOf(false, true)) {
                val renders = distinctRenders(mirrored, cropped)
                assertTrue(renders > 10, "mirrored=$mirrored cropped=$cropped drew only $renders pictures")
            }
        }
    }
}
