package org.yapyap.media

import kotlin.test.Test
import kotlin.test.assertEquals
import org.yapyap.protocol.envelopes.MediaSize

class CameraModeTest {
    private val hd = VideoFormat(MediaSize(1280, 720), 30)

    @Test
    fun cameraMode_severalThatFit_takesTheLargestAtItsHighestRate() {
        val supported = listOf(
            CameraMode(640, 480, 30),
            CameraMode(1280, 720, 15),
            CameraMode(1280, 720, 30),
            CameraMode(1280, 720, 60),
            CameraMode(1920, 1080, 30),
        )
        assertEquals(CameraMode(1280, 720, 30), cameraMode(supported, hd))
    }

    @Test
    fun cameraMode_noneThatFits_asksForTheFormatItself() {
        assertEquals(CameraMode(1280, 720, 30), cameraMode(listOf(CameraMode(1920, 1080, 30)), hd))
        assertEquals(CameraMode(1280, 720, 30), cameraMode(emptyList(), hd))
    }

    @Test
    fun cameraMode_noSizeAskedFor_staysWithin720p() {
        val supported = listOf(CameraMode(960, 540, 30), CameraMode(3840, 2160, 30))
        assertEquals(CameraMode(960, 540, 30), cameraMode(supported, VideoFormat(maxSize = null, frameRate = 30)))
    }
}
