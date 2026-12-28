package org.yapyap.media

import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoFrame as NativeFrame

/**
 * Hands [frames] what the system draws of a recorded screen into [textures]. It draws only what changes, so the last frame
 * is taken again every [StillPicture.OFFER_AGAIN] and goes out when [still] lets it: the picture still has to get sharp,
 * and whoever starts watching then needs it. Everything runs on the textures' thread.
 */
internal class DrawnFrames(
    private val textures: SurfaceTextureHelper,
    private val still: StillPicture,
    private val frames: (NativeFrame) -> Unit,
) {
    private var again = false
    private val takeAgain = Runnable {
        again = true
        textures.forceFrame()
    }

    fun start(): Unit = textures.startListening(::received)

    fun stop() {
        textures.stopListening()
        textures.handler.removeCallbacks(takeAgain)
    }

    private fun received(frame: NativeFrame) {
        if (again) again = false else still.sendAgain()
        // One taken again has the time it was drawn at, and libwebrtc drops a frame that is no newer than the last.
        if (still.passes()) frames(NativeFrame(frame.buffer, frame.rotation, System.nanoTime()))
        textures.handler.removeCallbacks(takeAgain)
        textures.handler.postDelayed(takeAgain, StillPicture.OFFER_AGAIN.inWholeMilliseconds)
    }
}
