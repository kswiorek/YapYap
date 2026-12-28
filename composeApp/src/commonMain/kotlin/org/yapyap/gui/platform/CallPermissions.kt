package org.yapyap.gui.platform

/**
 * Asks for what a call needs that the user has not granted yet, where the platform asks (Android: the microphone, and
 * nearby devices, for a Bluetooth headset's name); returns once they answered, true when the
 * microphone may be used. Without it a call is joined listening only.
 */
expect suspend fun askCallPermissions(): Boolean

/** Asks for the camera where the platform asks and the user has not granted it; true when it may be used. */
expect suspend fun askCameraPermission(): Boolean
