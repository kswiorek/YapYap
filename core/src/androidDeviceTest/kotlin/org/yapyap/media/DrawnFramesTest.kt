package org.yapyap.media

import android.graphics.Color
import android.view.Surface
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.webrtc.EglBase
import org.webrtc.PeerConnectionFactory
import org.webrtc.SurfaceTextureHelper
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** Android draws a recorded screen only when it changes, so a picture drawn once has to go out again by itself. */
class DrawnFramesTest {

    @Test
    fun picture_drawnOnce_goesOutAgainWithALaterTime() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions(),
        )
        val egl = EglBase.create()
        val textures = SurfaceTextureHelper.create("drawn-frames", egl.eglBaseContext)
        textures.setTextureSize(64, 64)
        val surface = Surface(textures.surfaceTexture)
        val received = Channel<Pair<Long, Int>>(Channel.UNLIMITED)
        val still = StillPicture(30.seconds, repeat = null, offerAgain = 1.seconds, TimeSource.Monotonic)
        val frames = DrawnFrames(textures, still) { frame ->
            val picture = checkNotNull(frame.buffer.toI420())
            received.trySend(frame.timestampNs to (picture.dataY.get(0).toInt() and 0xFF))
            picture.release()
        }
        try {
            frames.start()
            val canvas = surface.lockCanvas(null)
            canvas.drawColor(Color.WHITE)
            surface.unlockCanvasAndPost(canvas)

            val (first, second, third) = withTimeout(20.seconds) { List(3) { received.receive() } }

            assertTrue(first.first < second.first && second.first < third.first)
            assertTrue(first.second > 200)
            assertEquals(listOf(first.second, first.second), listOf(second.second, third.second))
        } finally {
            frames.stop()
            surface.release()
            textures.dispose()
            egl.release()
        }
    }
}
