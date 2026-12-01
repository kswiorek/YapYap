package org.yapyap.gui.media

import io.github.kdroidfilter.composemediaplayer.VideoPlayerState

/**
 * The player loads its native bridge on first use, on its own background scope, where a missing
 * library would surface as an uncaught `UnsatisfiedLinkError`. Loading the bridge class here first
 * turns that into a plain "no video" answer, once per process.
 */
private val available: Boolean by lazy {
    val os = System.getProperty("os.name").orEmpty().lowercase()
    val bridge = when {
        "linux" in os -> "linux.LinuxNativeBridge"
        "mac" in os -> "mac.MacNativeBridge"
        "windows" in os -> "windows.WindowsNativeBridge"
        else -> return@lazy false
    }
    try {
        Class.forName(
            "io.github.kdroidfilter.composemediaplayer.$bridge",
            true,
            VideoPlayerState::class.java.classLoader,
        )
        true
    } catch (_: LinkageError) {
        // UnsatisfiedLinkError, or the bridge's initializer failing on it.
        false
    } catch (_: ReflectiveOperationException) {
        false
    }
}

actual fun videoPlaybackAvailable(): Boolean = available
