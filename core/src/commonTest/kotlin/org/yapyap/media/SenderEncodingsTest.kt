package org.yapyap.media

import org.yapyap.protocol.envelopes.MediaSize
import org.yapyap.protocol.envelopes.SourceKind
import org.yapyap.transport.webrtc.types.SenderDegradation
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class SenderEncodingsTest {

    private val p360 = VideoFormat(MediaSize(640, 360), 30)
    private val p720 = VideoFormat(MediaSize(1280, 720), 30)
    private val p1080 = VideoFormat(MediaSize(1920, 1080), 30)
    private val p1440 = VideoFormat(MediaSize(2560, 1440), 30)

    @Test
    fun senderEncoding_codecSettingOverride_usesTheSettingOverHardware() {
        val encoding = senderEncoding(
            SourceKind.CAMERA,
            p720,
            VideoContent.MOTION,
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
            VideoContent.DETAIL,
            VideoSettings(cameraCodec = VideoCodec.VP9, screenCodec = VideoCodec.H264),
            emptySet(),
        )

        assertEquals(listOf("video/H264"), encoding.codecs)
    }

    @Test
    fun senderEncoding_hardwareAv1AndH264_prefersAv1() {
        val encoding = senderEncoding(SourceKind.CAMERA, p720, VideoContent.MOTION, VideoSettings(), setOf(VideoCodec.H264, VideoCodec.AV1))

        assertEquals(listOf("video/AV1"), encoding.codecs)
    }

    @Test
    fun senderEncoding_hardwareH264Only_prefersH264() {
        val encoding = senderEncoding(SourceKind.SCREEN, p720, VideoContent.DETAIL, VideoSettings(), setOf(VideoCodec.H264))

        assertEquals(listOf("video/H264"), encoding.codecs)
    }

    @Test
    fun senderEncoding_hardwareVp9Only_fallsBackToSoftwareDefault() {
        val encoding = senderEncoding(SourceKind.CAMERA, p720, VideoContent.MOTION, VideoSettings(), setOf(VideoCodec.VP9))

        assertEquals(listOf("video/VP8"), encoding.codecs)
    }

    @Test
    fun senderEncoding_noHardwareCamera_usesVp8() {
        val encoding = senderEncoding(SourceKind.CAMERA, p720, VideoContent.MOTION, VideoSettings(), emptySet())

        assertEquals(listOf("video/VP8"), encoding.codecs)
    }

    @Test
    fun senderEncoding_noHardwareScreen_usesVp9() {
        val encoding = senderEncoding(SourceKind.SCREEN, p720, VideoContent.DETAIL, VideoSettings(), emptySet())

        assertEquals(listOf("video/VP9"), encoding.codecs)
    }

    @Test
    fun senderEncoding_camera360p_capsBitrateAt600k() {
        assertEquals(600_000, senderEncoding(SourceKind.CAMERA, p360, VideoContent.MOTION, VideoSettings(), emptySet()).maxBitrateBps)
    }

    @Test
    fun senderEncoding_camera720p_capsBitrateAt1500k() {
        assertEquals(1_500_000, senderEncoding(SourceKind.CAMERA, p720, VideoContent.MOTION, VideoSettings(), emptySet()).maxBitrateBps)
    }

    @Test
    fun senderEncoding_cameraWithoutSize_capsBitrateAt1500k() {
        val format = VideoFormat(null, 30)

        assertEquals(1_500_000, senderEncoding(SourceKind.CAMERA, format, VideoContent.MOTION, VideoSettings(), emptySet()).maxBitrateBps)
    }

    @Test
    fun senderEncoding_screen720p_capsBitrateAt2500k() {
        assertEquals(2_500_000, senderEncoding(SourceKind.SCREEN, p720, VideoContent.DETAIL, VideoSettings(), emptySet()).maxBitrateBps)
    }

    @Test
    fun senderEncoding_smallScreens_getLowerCaps() {
        fun cap(width: Int, height: Int) =
            senderEncoding(SourceKind.SCREEN, VideoFormat(MediaSize(width, height), 30), VideoContent.DETAIL, VideoSettings(), emptySet())
                .maxBitrateBps

        assertEquals(1_000_000, cap(640, 360))
        assertEquals(1_500_000, cap(854, 480))
    }

    @Test
    fun senderEncoding_sourceFrameRate_leavesItToTheSource() {
        val encoding = senderEncoding(SourceKind.SCREEN, VideoFormat(null, VideoFormat.MAX_FRAME_RATE), VideoContent.DETAIL, VideoSettings(), emptySet())

        assertEquals(VideoFormat.MAX_FRAME_RATE, encoding.maxFrameRate)
        assertEquals(9_000_000, encoding.maxBitrateBps)
    }

    @Test
    fun senderEncoding_screen1080p_capsBitrateAt4m() {
        assertEquals(4_000_000, senderEncoding(SourceKind.SCREEN, p1080, VideoContent.DETAIL, VideoSettings(), emptySet()).maxBitrateBps)
    }

    @Test
    fun senderEncoding_screen1440p_capsBitrateAt6m() {
        assertEquals(6_000_000, senderEncoding(SourceKind.SCREEN, p1440, VideoContent.DETAIL, VideoSettings(), emptySet()).maxBitrateBps)
    }

    @Test
    fun senderEncoding_screenSource_capsBitrateAt6m() {
        val format = VideoFormat(null, 30)

        assertEquals(6_000_000, senderEncoding(SourceKind.SCREEN, format, VideoContent.DETAIL, VideoSettings(), emptySet()).maxBitrateBps)
    }

    @Test
    fun senderEncoding_screen1080pAt60fps_raisesBitrateBy1Point5() {
        val format = VideoFormat(MediaSize(1920, 1080), 60)

        assertEquals(6_000_000, senderEncoding(SourceKind.SCREEN, format, VideoContent.DETAIL, VideoSettings(), emptySet()).maxBitrateBps)
    }

    @Test
    fun senderEncoding_screen720pAt15fps_lowersBitrateBy0Point6() {
        val format = VideoFormat(MediaSize(1280, 720), 15)

        assertEquals(1_500_000, senderEncoding(SourceKind.SCREEN, format, VideoContent.DETAIL, VideoSettings(), emptySet()).maxBitrateBps)
    }

    @Test
    fun senderEncoding_cameraAt60fps_keepsBitrateUnchanged() {
        val format = VideoFormat(MediaSize(1280, 720), 60)

        assertEquals(1_500_000, senderEncoding(SourceKind.CAMERA, format, VideoContent.MOTION, VideoSettings(), emptySet()).maxBitrateBps)
    }

    @Test
    fun senderEncoding_frameRate_isTheFormats() {
        val encoding = senderEncoding(SourceKind.SCREEN, VideoFormat(null, 60), VideoContent.DETAIL, VideoSettings(), emptySet())

        assertEquals(60, encoding.maxFrameRate)
    }

    @Test
    fun senderEncoding_camera_keepsFrameRate() {
        assertEquals(
            SenderDegradation.FRAME_RATE,
            senderEncoding(SourceKind.CAMERA, p720, VideoContent.MOTION, VideoSettings(), emptySet()).keep
        )
    }

    @Test
    fun senderEncoding_screen_keepsResolution() {
        assertEquals(
            SenderDegradation.RESOLUTION,
            senderEncoding(SourceKind.SCREEN, p720, VideoContent.DETAIL, VideoSettings(), emptySet()).keep
        )
    }

    @Test
    fun senderEncoding_screenForMotion_keepsFrameRate() {
        assertEquals(
            SenderDegradation.FRAME_RATE,
            senderEncoding(SourceKind.SCREEN, p720, VideoContent.MOTION, VideoSettings(), emptySet()).keep
        )
    }

    @Test
    fun senderEncoding_limit_lowersSizeFrameRateAndBitrate() {
        val encoding = limitedShare(VideoLimit(MediaSize(1280, 720), maxFrameRate = 10, maxBitrate = Bitrate(200_000)))

        assertEquals(MediaSize(1280, 720), encoding.maxSize)
        assertEquals(10, encoding.maxFrameRate)
        assertEquals(200_000, encoding.maxBitrateBps)
    }

    @Test
    fun senderEncoding_limitWithoutBitrate_takesTheBitrateOfTheSmallerSize() {
        val encoding = limitedShare(VideoLimit(MediaSize(1280, 720), maxFrameRate = 10))

        assertEquals(1_500_000, encoding.maxBitrateBps)
    }

    @Test
    fun senderEncoding_limitAboveTheShare_raisesNothing() {
        val encoding = limitedShare(VideoLimit(MediaSize(2560, 1440), maxFrameRate = 60, maxBitrate = Bitrate(50_000_000)))

        assertEquals(30, encoding.maxFrameRate)
        assertEquals(4_000_000, encoding.maxBitrateBps)
    }

    private fun limitedShare(limit: VideoLimit) =
        senderEncoding(SourceKind.SCREEN, p1080, VideoContent.DETAIL, VideoSettings(), emptySet(), limit)

    @Test
    fun senderEncoding_uploadBudget_isTheBudgetInBitsPerSecond() {
        val settings = VideoSettings(uploadBudget = Bitrate(3_000_000L))

        assertEquals(3_000_000, senderEncoding(SourceKind.CAMERA, p720, VideoContent.MOTION, settings, emptySet()).budgetBps)
    }

    @Test
    fun senderEncoding_hugeUploadBudget_capsAtIntMax() {
        val settings = VideoSettings(uploadBudget = Bitrate(Long.MAX_VALUE))

        assertEquals(Int.MAX_VALUE, senderEncoding(SourceKind.CAMERA, p720, VideoContent.MOTION, settings, emptySet()).budgetBps)
    }

    @Test
    fun senderEncoding_noUploadBudget_isNull() {
        assertNull(senderEncoding(SourceKind.CAMERA, p720, VideoContent.MOTION, VideoSettings(), emptySet()).budgetBps)
    }

    @Test
    fun senderEncoding_micRole_throws() {
        assertFailsWith<IllegalArgumentException> {
            senderEncoding(SourceKind.MIC, p720, VideoContent.MOTION, VideoSettings(), emptySet())
        }
    }
}
