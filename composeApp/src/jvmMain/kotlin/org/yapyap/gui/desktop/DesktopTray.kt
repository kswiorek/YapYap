package org.yapyap.gui.desktop

import kotlinx.coroutines.flow.StateFlow
import org.yapyap.gui.platform.DesktopOs

/** The texts of the tray icon's menu. */
class TrayLabels(val open: String, val quit: String)

/**
 * The app's icon in the desktop's tray, which keeps the app reachable while its window is hidden. A click opens the
 * window; its menu opens it or quits.
 */
interface DesktopTray {
    /**
     * Whether the desktop shows the icon now. A desktop without a tray (GNOME without an extension) never does, and one
     * that starts its tray after the app does later.
     */
    val available: StateFlow<Boolean>

    /** Adds the icon. [onOpen] and [onQuit] may be called on any thread. */
    fun start(labels: TrayLabels, onOpen: () -> Unit, onQuit: () -> Unit)

    /** Tells the user something about the tray in a notification. */
    fun notice(title: String, body: String)
}

/** The tray of this desktop: over D-Bus on Linux, whose Wayland toolkit has none, and AWT's elsewhere. */
fun desktopTray(): DesktopTray? =
    if (DesktopOs.current == DesktopOs.Linux) StatusNotifierTray.ofThisSession() else AwtTray(AwtTrayIcon)
