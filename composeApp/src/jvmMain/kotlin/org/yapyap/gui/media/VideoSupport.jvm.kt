package org.yapyap.gui.media

import com.sun.jna.NativeLibrary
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

/**
 * GStreamer traps SIGSEGV while it loads a plugin and exits the process (status 255) when one arrives. In a JVM
 * that trap is wrong: the JVM raises and handles SIGSEGV itself all the time (safepoints, null checks), so one
 * landing while a chat's video embed loads its plugins killed the app. Turned off once at startup, before any
 * video (embed, poster or player) loads GStreamer; a plugin that really crashes then shows as a JVM crash with its
 * report. Only Linux plays video through GStreamer; without it this does nothing.
 */
fun disableGstreamerSegtrap() {
    if ("linux" !in System.getProperty("os.name").orEmpty().lowercase()) return
    try {
        NativeLibrary.getInstance("gstreamer-1.0").getFunction("gst_segtrap_set_enabled").invokeVoid(arrayOf(0))
    } catch (_: UnsatisfiedLinkError) {
        // No GStreamer.
    }
}
