package org.yapyap.media

import kotlin.jvm.JvmInline
import org.yapyap.protocol.LocalSourceId

/** A device's id, stable while it stays connected; it means nothing outside this device. */
public data class MediaDeviceId(val value: String) {
    init {
        require(value.isNotBlank()) { "MediaDeviceId cannot be blank" }
    }
}

public enum class MediaDeviceKind {
    MIC,
    SPEAKER,
    CAMERA,

    /** A whole screen to share. */
    SCREEN,

    /** One window to share. */
    WINDOW,
}

/**
 * A capture or playout device as the pickers show it. A [systemPicker] entry stands for the platform's own dialog
 * (the Wayland portal, a phone's), which picks what is shared when the source opens. What the system has no name for has
 * an empty [label], for the GUI to name: a [systemPicker] entry, a phone's own microphone, its built-in outputs by
 * their [route] and its cameras by their [facing].
 */
public data class MediaDevice(
    val id: MediaDeviceId,
    val kind: MediaDeviceKind,
    val label: String,
    val systemPicker: Boolean = false,
    val route: AudioRoute? = null,
    val facing: CameraFacing? = null,
)

/** Which way a phone's camera looks; a webcam has none. */
public enum class CameraFacing {
    /** At the user, beside the screen. */
    FRONT,

    /** Away from the user. */
    BACK,
}

/** Which of a phone's outputs a [MediaDeviceKind.SPEAKER] is; the desktop's sound cards have none. */
public enum class AudioRoute {
    /** The earpiece, held to the ear. */
    EARPIECE,

    /** The loudspeaker. */
    LOUDSPEAKER,

    /** Headphones or a headset, on a wire or over USB. */
    HEADSET,

    /** A Bluetooth headset, speaker or hearing aid. */
    BLUETOOTH,
}

/** A frame size in pixels. */
public data class VideoSize(val width: Int, val height: Int) {
    init {
        require(width > 0 && height > 0) { "A frame size is positive: ${width}x$height" }
    }
}

/**
 * The format a camera or screen is captured at (docs/modules/av/design.md §9): frames of at most [maxSize] (null: the
 * source's own size) at [frameRate] frames a second (null: as often as the source draws, up to [MAX_FRAME_RATE]). A
 * camera takes its closest format at or below it; libwebrtc lowers it further under load.
 */
public data class VideoFormat(val maxSize: VideoSize?, val frameRate: Int?) {
    init {
        require(frameRate == null || frameRate in 1..MAX_FRAME_RATE) { "Frame rate is 1 to $MAX_FRAME_RATE: $frameRate" }
    }

    /** The most frames a second there may be. */
    internal val highestFrameRate: Int get() = frameRate ?: MAX_FRAME_RATE

    /** This format with the size and frame rate [limit] leaves of it. */
    public fun within(limit: VideoLimit): VideoFormat = VideoFormat(
        listOfNotNull(maxSize, limit.maxSize).minByOrNull { it.height },
        listOfNotNull(frameRate, limit.maxFrameRate).minOrNull(),
    )

    public companion object {
        public const val MAX_FRAME_RATE: Int = 240
        public val CAMERA_360P: VideoFormat = VideoFormat(VideoSize(640, 360), 30)
        public val CAMERA_720P: VideoFormat = VideoFormat(VideoSize(1280, 720), 30)
    }
}

/**
 * What a video shows, so what its encoder keeps when the connection or the CPU cannot hold everything
 * (docs/modules/av/design.md §9).
 */
public enum class VideoContent {
    /** Text and still pictures: every frame stays sharp, and fewer of them are sent. */
    DETAIL,

    /** Movement: it stays smooth, and the frames get smaller. */
    MOTION,
}

/** A video codec a sender may prefer (docs/modules/av/design.md §9). */
public enum class VideoCodec(public val mimeType: String) {
    VP8("video/VP8"),
    VP9("video/VP9"),
    H264("video/H264"),
    AV1("video/AV1"),
}

/** A rate of bits a second, as an upload budget. */
@JvmInline
public value class Bitrate(public val bitsPerSecond: Long) {
    init {
        require(bitsPerSecond > 0) { "A bitrate is positive: $bitsPerSecond" }
    }

    /** The bits a second as libwebrtc and the wire take them; more than fit are as many as fit. */
    internal fun toIntBps(): Int = bitsPerSecond.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
}

/**
 * The video settings the GUI saves and hands to [Media.setVideoSettings] (docs/modules/av/design.md §12.4.11): a codec to
 * prefer for cameras and for screens (null: the GPU's, else VP8 for cameras and VP9 for screens), which the next track a
 * connection takes is sent with, and the most all video is sent in together, whatever its kind and over every connection
 * (null: no cap), which also applies to the video being sent.
 */
public data class VideoSettings(
    val cameraCodec: VideoCodec? = null,
    val screenCodec: VideoCodec? = null,
    val uploadBudget: Bitrate? = null,
)

/**
 * The most of a video somebody takes (docs/modules/av/design.md §9), e.g. on a metered connection: frames of at most
 * [maxSize], at most [maxFrameRate] of them a second, in at most [maxBitrate]. Null leaves that to the video.
 */
public data class VideoLimit(
    val maxSize: VideoSize? = null,
    val maxFrameRate: Int? = null,
    val maxBitrate: Bitrate? = null,
) {
    init {
        require(maxFrameRate == null || maxFrameRate in 1..VideoFormat.MAX_FRAME_RATE) {
            "Frame rate is 1 to ${VideoFormat.MAX_FRAME_RATE}: $maxFrameRate"
        }
    }

    public companion object {
        /** No limit at all. */
        public val NONE: VideoLimit = VideoLimit()
    }
}

/** What [Media.open] gave. */
public sealed interface OpenResult {
    /** The device captures into [source] until it is closed. */
    public data class Opened(val source: LocalSourceId) : OpenResult

    /** The device is no longer connected. */
    public data object DeviceGone : OpenResult

    /** The device is there but could not be opened, e.g. another program holds it. */
    public data object Failed : OpenResult

    /** The user dismissed the system's picker (the Wayland portal's, a phone's) without choosing; nothing was opened. */
    public data object Cancelled : OpenResult
}

/** [MediaNative] asked the system's picker for a screen, and the user dismissed it. */
internal class ScreenPickCancelledException : Exception("The screen picker was dismissed")

/** [MediaNative] found no connected device behind [device]. */
internal class MediaDeviceGoneException(device: MediaDeviceId) : Exception("No connected device $device")

/** An app's id for [DesktopAudio.App], from [Media.listAudioApps]: opaque, and good only on this device for this run. */
public data class AudioAppId(val value: String) {
    init {
        require(value.isNotBlank()) { "AudioAppId must not be blank" }
    }
}

/** An app playing sound, as [Media.listAudioApps] found it. */
public data class AudioApp(val id: AudioAppId, val name: String)

/** What a screen share's sound captures (docs/history/av/plan.md 3.13). */
public sealed interface DesktopAudio {
    /** Everything playing except YapYap: our own playout of the call would echo back to the others. */
    public data object AllButOurs : DesktopAudio

    /** One app, with the processes it started; nothing while it plays nothing. */
    public data class App(val app: AudioAppId) : DesktopAudio
}

/** Audio processing for a captured source; all on by default, as calls want them. */
public data class AudioOptions(
    val echoCancellation: Boolean = true,
    val noiseSuppression: Boolean = true,
    val autoGainControl: Boolean = true,
)

/**
 * One decoded video frame, upright, handed to a [Media.showVideo] callback. Valid only during that callback, on the media
 * stack's decode thread: copy what you keep with [writeBgra], or skip it (a skipped frame costs nothing).
 */
public interface VideoFrame {
    public val width: Int
    public val height: Int

    /** Writes the frame into [into] as packed BGRA rows, 4 bytes a pixel; [into] holds at least width × height × 4. */
    public fun writeBgra(into: ByteArray)
}

/** Frames going to a [Media.showVideo] callback; [close] stops them, and a closed source or ended stream ends them. */
public interface VideoSubscription {
    /** Stops the frames, once; later calls do nothing. Frames may still arrive until the media thread gets to it. */
    public fun close()
}

/** When the microphone sends, besides mute (docs/modules/av/design.md §8.3, §12.4.5). In `media`, since the mic test takes it too. */
public sealed interface VoiceGate {
    /**
     * While the microphone hears speech, as both checks asked for agree: [voice] while libwebrtc's voice detector
     * hears a voice, [loudness] while the microphone's level (0..1, as the level meters show it) is at or above it.
     * Each goes on for a short hangover after it stops, bridging the pauses between words. With neither (no voice
     * check, and no loudness or 0) the microphone always sends.
     */
    public data class VoiceActivity(val voice: Boolean = true, val loudness: Double? = null) : VoiceGate {
        init {
            require(loudness == null || loudness in 0.0..1.0) { "A loudness threshold is in [0, 1]: $loudness" }
        }
    }

    /** While the push-to-talk key is held (`CallService.setTransmitting`). */
    public data object PushToTalk : VoiceGate
}
