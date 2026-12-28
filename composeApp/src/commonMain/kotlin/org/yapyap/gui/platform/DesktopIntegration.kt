package org.yapyap.gui.platform

import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.flow.StateFlow

/** What the desktop app does outside its window, for the settings. */
interface DesktopIntegration {
    /** Whether the desktop shows the app's tray icon now; closing the window quits the app where it does not. */
    val trayAvailable: StateFlow<Boolean>

    /** The app's start with the computer; null where this start of it cannot be repeated (a development run). */
    val autostart: Autostart?
}

/** The system's own list of programs it starts at login. Both calls throw when the system refuses. */
interface Autostart {
    /** Whether the system starts the app, also when its own settings changed that. */
    suspend fun isOn(): Boolean

    suspend fun set(on: Boolean)
}

/** Null where there is nothing outside a window (a phone) or this start goes without it (`--standalone`). */
val LocalDesktopIntegration = staticCompositionLocalOf<DesktopIntegration?> { null }
