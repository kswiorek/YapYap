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
