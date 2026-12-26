package org.yapyap.gui.platform

import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.flow.StateFlow

/** What the desktop app does outside its window, for the settings. */
interface DesktopIntegration {
    /** Whether the desktop shows the app's tray icon now; closing the window quits the app where it does not. */
    val trayAvailable: StateFlow<Boolean>
}

/** Null where there is nothing outside a window (a phone) or this start goes without it (`--standalone`). */
val LocalDesktopIntegration = staticCompositionLocalOf<DesktopIntegration?> { null }
