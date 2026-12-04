package org.yapyap.media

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
 * (the Wayland portal), which picks what is shared when the source opens; its [label] is empty, for the GUI to
 * name it.
 */
public data class MediaDevice(
    val id: MediaDeviceId,
    val kind: MediaDeviceKind,
    val label: String,
    val systemPicker: Boolean = false,
)

/**
 * The format a camera is captured at (docs/av/design.md §8.2); the closest the camera offers at or below it is
 * used, and libwebrtc lowers it further under load.
 */
public enum class CaptureQuality(public val width: Int, public val height: Int, public val frameRate: Int) {
    SD(640, 360, 30),
    HD(1280, 720, 30),

    /** For screens, whose text needs the pixels. */
    FHD(1920, 1080, 30),
}

/** What [Media.open] gave. */
public sealed interface OpenResult {
    /** The device captures into [source] until it is closed. */
    public data class Opened(val source: LocalSourceId) : OpenResult

    /** The device is no longer connected. */
    public data object DeviceGone : OpenResult

    /** The device is there but could not be opened, e.g. another program holds it. */
    public data object Failed : OpenResult

    /** The user dismissed the system's picker (a Wayland portal dialog) without choosing; nothing was opened. */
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

/** What a screen share's sound captures (docs/av/plan.md 3.13). */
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
 * One decoded video frame handed to a [Media.showVideo] callback. Valid only during that callback, on the media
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
