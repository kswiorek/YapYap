package org.yapyap.gui.screens.settings

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type

/**
 * Takes the next key pressed in the settings modal, for a key binding such as push-to-talk's. The modal's root
 * reads every key first ([onPreviewKey]) and holds focus while one is awaited ([focus]), so the binding's own button
 * need not keep focus, which a click can move. One binding waits at a time: a new [start] replaces the last.
 */
class KeyCapture(private val focus: FocusRequester) {
    private class Waiting(val owner: Any, val onKey: (Key) -> Unit)

    private var waiting by mutableStateOf<Waiting?>(null)

    /** Whether [owner]'s [start] still waits for its key. */
    fun isWaiting(owner: Any): Boolean = waiting?.owner == owner

    /** Hands the next key pressed to [onKey], for [owner]. */
    fun start(owner: Any, onKey: (Key) -> Unit) {
        waiting = Waiting(owner, onKey)
        focus.requestFocus()
    }

    /** Stops waiting, for anyone when [owner] is null; true when a wait was stopped. */
    fun cancel(owner: Any? = null): Boolean {
        val current = waiting ?: return false
        if (owner != null && current.owner != owner) return false
        waiting = null
        return true
    }

    /** The modal root's preview of every key: a key pressed while one is awaited goes to its owner, and no further. */
    fun onPreviewKey(event: KeyEvent): Boolean {
        val current = waiting ?: return false
        if (event.type == KeyEventType.KeyDown) {
            waiting = null
            current.onKey(event.key)
        }
        return true
    }
}

/** The settings modal's [KeyCapture]; null outside it. */
val LocalKeyCapture = staticCompositionLocalOf<KeyCapture?> { null }
