package org.yapyap.gui.platform

import androidx.compose.runtime.staticCompositionLocalOf

/** Gives a video the phone's whole screen. */
interface FullScreen {
    /**
     * Hides the system's bars and keeps the screen on; [landscape] also turns the app on its side, however the phone is
     * held and even with its rotation locked. Can be called again to change [landscape].
     */
    fun enter(landscape: Boolean)

    /** Back to how the system shows the app. */
    fun exit()
}

/** Null where the app has windows of its own, and fullscreen is one of them (the desktop's `StreamWindows`). */
val LocalFullScreen = staticCompositionLocalOf<FullScreen?> { null }
