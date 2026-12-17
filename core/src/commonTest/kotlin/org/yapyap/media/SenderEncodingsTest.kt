package org.yapyap.media

import org.yapyap.protocol.envelopes.SourceKind
import org.yapyap.transport.webrtc.types.SenderDegradation
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class SenderEncodingsTest {

    private val p360 = VideoFormat(VideoSize(640, 360), 30)
    private val p720 = VideoFormat(VideoSize(1280, 720), 30)
    private val p1080 = VideoFormat(VideoSize(1920, 1080), 30)
    private val p1440 = VideoFormat(VideoSize(2560, 1440), 30)

    @Test
    fun senderEncoding_codecSettingOverride_usesTheSettingOverHardware() {
        val encoding = senderEncoding(
            SourceKind.CAMERA,
            p720,
            VideoSettings(cameraCodec = VideoCodec.VP9),
            setOf(VideoCodec.AV1, VideoCodec.H264),
        )

        assertEquals(listOf("video/VP9"), encoding.codecs)
    }

    @Test
    fun senderEncoding_screenCodecSettingOverride_leavesCameraCodecAlone() {
        val encoding = senderEncoding(
            SourceKind.SCREEN,
            p720,
            VideoSettings(cameraCodec = VideoCodec.VP9, screenCodec = VideoCodec.H264),
            emptySet(),
        )

        assertEquals(listOf("video/H264"), encoding.codecs)
    }

    @Test
    fun senderEncoding_hardwareAv1AndH264_prefersAv1() {
        val encoding = senderEncoding(SourceKind.CAMERA, p720, VideoSettings(), setOf(VideoCodec.H264, VideoCodec.AV1))

        assertEquals(listOf("video/AV1"), encoding.codecs)
    }

    @Test
    fun senderEncoding_hardwareH264Only_prefersH264() {
        val encoding = senderEncoding(SourceKind.SCREEN, p720, VideoSettings(), setOf(VideoCodec.H264))

        assertEquals(listOf("video/H264"), encoding.codecs)
    }

    @Test
    fun senderEncoding_hardwareVp9Only_fallsBackToSoftwareDefault() {
        val encoding = senderEncoding(SourceKind.CAMERA, p720, VideoSettings(), setOf(VideoCodec.VP9))

        assertEquals(listOf("video/VP8"), encoding.codecs)
    }

    @Test
    fun senderEncoding_noHardwareCamera_usesVp8() {
        val encoding = senderEncoding(SourceKind.CAMERA, p720, VideoSettings(), emptySet())

        assertEquals(listOf("video/VP8"), encoding.codecs)
    }

    @Test
    fun senderEncoding_noHardwareScreen_usesVp9() {
        val encoding = senderEncoding(SourceKind.SCREEN, p720, VideoSettings(), emptySet())

        assertEquals(listOf("video/VP9"), encoding.codecs)
    }

    @Test
    fun senderEncoding_camera360p_capsBitrateAt600k() {
        assertEquals(600_000, senderEncoding(SourceKind.CAMERA, p360, VideoSettings(), emptySet()).maxBitrateBps)
    }

    @Test
    fun senderEncoding_camera720p_capsBitrateAt1500k() {
        assertEquals(1_500_000, senderEncoding(SourceKind.CAMERA, p720, VideoSettings(), emptySet()).maxBitrateBps)
    }

    @Test
    fun senderEncoding_cameraWithoutSize_capsBitrateAt1500k() {
        val format = VideoFormat(null, 30)

        assertEquals(1_500_000, senderEncoding(SourceKind.CAMERA, format, VideoSettings(), emptySet()).maxBitrateBps)
    }

    @Test
    fun senderEncoding_screen720p_capsBitrateAt2500k() {
        assertEquals(2_500_000, senderEncoding(SourceKind.SCREEN, p720, VideoSettings(), emptySet()).maxBitrateBps)
    }

    @Test
    fun senderEncoding_screen1080p_capsBitrateAt4m() {
        assertEquals(4_000_000, senderEncoding(SourceKind.SCREEN, p1080, VideoSettings(), emptySet()).maxBitrateBps)
    }

    @Test
    fun senderEncoding_screen1440p_capsBitrateAt6m() {
        assertEquals(6_000_000, senderEncoding(SourceKind.SCREEN, p1440, VideoSettings(), emptySet()).maxBitrateBps)
    }

    @Test
    fun senderEncoding_screenSource_capsBitrateAt6m() {
        val format = VideoFormat(null, 30)

        assertEquals(6_000_000, senderEncoding(SourceKind.SCREEN, format, VideoSettings(), emptySet()).maxBitrateBps)
    }

    @Test
    fun senderEncoding_screen1080pAt60fps_raisesBitrateBy1Point5() {
        val format = VideoFormat(VideoSize(1920, 1080), 60)

        assertEquals(6_000_000, senderEncoding(SourceKind.SCREEN, format, VideoSettings(), emptySet()).maxBitrateBps)
    }

    @Test
    fun senderEncoding_screen720pAt15fps_lowersBitrateBy0Point6() {
        val format = VideoFormat(VideoSize(1280, 720), 15)

        assertEquals(1_500_000, senderEncoding(SourceKind.SCREEN, format, VideoSettings(), emptySet()).maxBitrateBps)
    }

    @Test
    fun senderEncoding_cameraAt60fps_keepsBitrateUnchanged() {
        val format = VideoFormat(VideoSize(1280, 720), 60)

        assertEquals(1_500_000, senderEncoding(SourceKind.CAMERA, format, VideoSettings(), emptySet()).maxBitrateBps)
    }

    @Test
    fun senderEncoding_frameRate_isTheFormats() {
        val encoding = senderEncoding(SourceKind.SCREEN, VideoFormat(null, 60), VideoSettings(), emptySet())

        assertEquals(60, encoding.maxFrameRate)
    }

    @Test
    fun senderEncoding_camera_keepsFrameRate() {
        assertEquals(
            SenderDegradation.FRAME_RATE,
            senderEncoding(SourceKind.CAMERA, p720, VideoSettings(), emptySet()).keep
        )
    }

    @Test
    fun senderEncoding_screen_keepsResolution() {
        assertEquals(
            SenderDegradation.RESOLUTION,
            senderEncoding(SourceKind.SCREEN, p720, VideoSettings(), emptySet()).keep
        )
    }

    @Test
    fun senderEncoding_uploadBudget_isTheBudgetInBitsPerSecond() {
        val settings = VideoSettings(uploadBudget = Bitrate(3_000_000L))

        assertEquals(3_000_000, senderEncoding(SourceKind.CAMERA, p720, settings, emptySet()).budgetBps)
    }

    @Test
    fun senderEncoding_hugeUploadBudget_capsAtIntMax() {
        val settings = VideoSettings(uploadBudget = Bitrate(Long.MAX_VALUE))

        assertEquals(Int.MAX_VALUE, senderEncoding(SourceKind.CAMERA, p720, settings, emptySet()).budgetBps)
    }

    @Test
    fun senderEncoding_noUploadBudget_isNull() {
        assertNull(senderEncoding(SourceKind.CAMERA, p720, VideoSettings(), emptySet()).budgetBps)
    }

    @Test
    fun senderEncoding_micRole_throws() {
        assertFailsWith<IllegalArgumentException> {
            senderEncoding(SourceKind.MIC, p720, VideoSettings(), emptySet())
        }
    }
}
