package org.yapyap.media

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
}

/** A capture or playout device as the pickers show it. */
public data class MediaDevice(
    val id: MediaDeviceId,
    val kind: MediaDeviceKind,
    val label: String,
)

/** Audio processing for a captured source; all on by default, as calls want them. */
internal data class AudioOptions(
    val echoCancellation: Boolean = true,
    val noiseSuppression: Boolean = true,
    val autoGainControl: Boolean = true,
)
