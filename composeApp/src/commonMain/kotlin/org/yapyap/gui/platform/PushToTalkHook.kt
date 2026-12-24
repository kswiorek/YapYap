package org.yapyap.gui.platform

import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * The push-to-talk key wherever focus is, so it works while a game or another app is in front
 * (docs/modules/av/design.md §12.4.5): the desktop's global shortcuts where it offers them (Wayland's portal), a global
 * keyboard hook elsewhere. Without one, the window's own key events are the only way.
 */
interface PushToTalkHook {
    /**
     * Presses (true) and releases (false) of [key], a Compose `Key.keyCode`, while collected; the first value, false,
     * says the hook is in place. Ends without a value where it cannot be put in place: the window's own key events
     * stay the way then. The hook sees the keyboard outside the window, so it is collected only while it is needed.
     */
    fun presses(key: Long): Flow<Boolean>

    /**
     * The key the desktop bound, as the desktop names it, where the desktop and not [presses]' key decides it (the
     * portal takes that key only as a suggestion); null elsewhere, and until it is known.
     */
    val systemTrigger: StateFlow<String?>

    /** Whether the desktop has its own settings for the shortcut ([configure]). */
    val configurable: Boolean

    /** Opens the desktop's own settings for the shortcut, suggesting [key]; does nothing where it has none. */
    suspend fun configure(key: Long?)
}

/** This platform's [PushToTalkHook]; null where there is none. */
val LocalPushToTalkHook = staticCompositionLocalOf<PushToTalkHook?> { null }
