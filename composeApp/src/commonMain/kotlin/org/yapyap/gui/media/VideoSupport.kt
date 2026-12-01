package org.yapyap.gui.media

import org.yapyap.orchestrator.file.FileSource

/**
 * Whether this device can play video at all. On the desktop the player links against the OS's
 * media stack (GStreamer on Linux), which may be missing; without it a video shows as a file card.
 */
expect fun videoPlaybackAvailable(): Boolean

/** What the player opens: a local path, or an Android content URI. */
fun FileSource.playerUri(): String = when (this) {
    is FileSource.LocalPath -> path.toString()
    is FileSource.ContentUri -> uri
}
