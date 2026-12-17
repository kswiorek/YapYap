package org.yapyap.gui.media

/**
 * Whether this device can play video at all. On the desktop the player links against the OS's
 * media stack (GStreamer on Linux), which may be missing; without it a video shows as a file card.
 */
expect fun videoPlaybackAvailable(): Boolean
