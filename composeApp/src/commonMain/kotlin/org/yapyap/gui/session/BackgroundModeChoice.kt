package org.yapyap.gui.session

/**
 * Whether the user chooses how the node runs while the app is not on screen
 * ([org.yapyap.gui.prefs.BackgroundMode]): only on Android, where the system otherwise stops it.
 */
expect fun backgroundModeChoice(): Boolean
