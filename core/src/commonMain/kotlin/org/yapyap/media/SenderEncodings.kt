package org.yapyap.media

import org.yapyap.protocol.envelopes.SourceKind
import org.yapyap.transport.webrtc.types.FrameSize
import org.yapyap.transport.webrtc.types.SenderDegradation
import org.yapyap.transport.webrtc.types.SenderEncoding
import kotlin.math.roundToInt

private val HARDWARE_PREFERENCE = listOf(VideoCodec.AV1, VideoCodec.H264)

/**
 * How a video source of [role] is sent (docs/modules/av/design.md §9): the codec the settings name, else the GPU's first of
 * AV1 and H.264 in [hardware], else VP8 for a camera and VP9 for a screen; the bitrate cap by frame size (a screen's
 * also by frame rate); the frame rate of [format]; what is kept under load (frame rate for motion, resolution for
 * detail); and the upload budget of [settings], if any. What a viewer takes at the most, [limit], lowers the size, frame
 * rate and bitrate.
 */
internal fun senderEncoding(
    role: SourceKind,
    format: VideoFormat,
    content: VideoContent,
    settings: VideoSettings,
    hardware: Set<VideoCodec>,
    limit: VideoLimit = VideoLimit.NONE,
): SenderEncoding {
    require(role == SourceKind.CAMERA || role == SourceKind.SCREEN) { "$role is not a video source" }
    val camera = role == SourceKind.CAMERA
    val codec = (if (camera) settings.cameraCodec else settings.screenCodec)
        ?: HARDWARE_PREFERENCE.firstOrNull { it in hardware }
        ?: if (camera) VideoCodec.VP8 else VideoCodec.VP9
    val sent = within(format, limit)
    val bitrate = videoBitrate(role, sent)
    return SenderEncoding(
        codecs = listOf(codec.mimeType),
        maxBitrateBps = limit.maxBitrate?.let { minOf(bitrate, bitsPerSecond(it)) } ?: bitrate,
        maxFrameRate = sent.frameRate ?: VideoFormat.MAX_FRAME_RATE,
        maxSize = limit.maxSize?.let { FrameSize(it.width, it.height) },
        keep = when (content) {
            VideoContent.DETAIL -> SenderDegradation.RESOLUTION
            VideoContent.MOTION -> SenderDegradation.FRAME_RATE
        },
        budgetBps = settings.uploadBudget?.let(::bitsPerSecond),
    )
}

/**
 * What of [limit] takes anything from a video source of [role] captured at [format]; what it is within already falls away.
 * A source of its own size may turn out to be within a limit on it: its frames then pass as they are.
 */
internal fun effectiveLimit(role: SourceKind, format: VideoFormat, limit: VideoLimit): VideoLimit {
    val bitrate = videoBitrate(role, within(format, limit))
    return VideoLimit(
        maxSize = limit.maxSize?.takeIf { it.height < (format.maxSize?.height ?: Int.MAX_VALUE) },
        maxFrameRate = limit.maxFrameRate?.takeIf { it < (format.frameRate ?: VideoFormat.MAX_FRAME_RATE) },
        maxBitrate = limit.maxBitrate?.takeIf { it.bitsPerSecond < bitrate },
    )
}

/** [format] with the size and frame rate [limit] leaves of it. */
private fun within(format: VideoFormat, limit: VideoLimit): VideoFormat = VideoFormat(
    listOfNotNull(format.maxSize, limit.maxSize).minByOrNull { it.height },
    listOfNotNull(format.frameRate, limit.maxFrameRate).minOrNull(),
)

private fun videoBitrate(role: SourceKind, format: VideoFormat): Int =
    if (role == SourceKind.CAMERA) cameraBitrate(format) else screenBitrate(format)

internal fun bitsPerSecond(rate: Bitrate): Int = rate.bitsPerSecond.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

private fun cameraBitrate(format: VideoFormat): Int =
    if ((format.maxSize?.height ?: Int.MAX_VALUE) <= 360) 600_000 else 1_500_000

private fun screenBitrate(format: VideoFormat): Int {
    val base = when (format.maxSize?.height) {
        in 1..360 -> 1_000_000.0
        in 361..480 -> 1_500_000.0
        in 481..720 -> 2_500_000.0
        in 721..1080 -> 4_000_000.0
        else -> 6_000_000.0
    }
    val frameRate = format.frameRate ?: VideoFormat.MAX_FRAME_RATE
    val byRate = when {
        frameRate >= 60 -> 1.5
        frameRate <= 15 -> 0.6
        else -> 1.0
    }
    return (base * byRate).roundToInt()
}
