package org.yapyap.gui.platform

/**
 * Asks for what a call needs that the user has not granted yet, where the platform asks (Android: the microphone, and
 * from Android 12 nearby devices, for a Bluetooth headset's name); returns once they answered, true when the
 * microphone may be used. Without it a call is joined listening only.
 */
expect suspend fun askCallPermissions(): Boolean
