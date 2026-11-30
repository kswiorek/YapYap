package org.yapyap.gui.screens.shell

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import org.yapyap.protocol.RoomId

/** Window-wide key bindings listed in Settings → Keybinds (Esc to close is each overlay's own). */
enum class ShellShortcut { QuickSwitcher, NewRoom, Settings, PreviousRoom, NextRoom, MarkAllRead }

/** The shortcut a key press triggers, or null. [primary] is Ctrl, or Cmd on macOS. */
fun shellShortcutFor(key: Key, primary: Boolean, alt: Boolean, shift: Boolean): ShellShortcut? = when {
    primary && !alt && !shift -> when (key) {
        Key.K -> ShellShortcut.QuickSwitcher
        Key.N -> ShellShortcut.NewRoom
        Key.Comma -> ShellShortcut.Settings
        else -> null
    }

    alt && !primary && !shift -> when (key) {
        Key.DirectionUp -> ShellShortcut.PreviousRoom
        Key.DirectionDown -> ShellShortcut.NextRoom
        else -> null
    }

    shift && !primary && !alt && key == Key.Escape -> ShellShortcut.MarkAllRead
    else -> null
}

/** The shortcut this key-down event triggers; other event types never do. */
fun KeyEvent.shellShortcut(): ShellShortcut? =
    if (type == KeyEventType.KeyDown) {
        shellShortcutFor(key, primary = isCtrlPressed || isMetaPressed, alt = isAltPressed, shift = isShiftPressed)
    } else {
        null
    }

/**
 * The room [step] places after [selected] in list order (negative steps go back), stopping at the
 * ends. With nothing selected a forward step picks the first room and a backward step the last.
 */
fun adjacentRoom(rooms: List<RoomId>, selected: RoomId?, step: Int): RoomId? {
    if (rooms.isEmpty()) return null
    val from = rooms.indexOf(selected)
    if (from < 0) return if (step > 0) rooms.first() else rooms.last()
    return rooms[(from + step).coerceIn(0, rooms.lastIndex)]
}
