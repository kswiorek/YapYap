package org.yapyap.gui.components

import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * The window's width class (docs/modules/gui/02-layout-and-adaptive.md §2), in the dp the app draws in (after the interface
 * zoom). It picks the shell's layout: Compact is one pane with a drawer and a bottom navigation bar, Medium the rail
 * beside one pane, Expanded the rail, room list and chat with the side panel over the chat, Wide the same with the
 * side panel docked beside the chat.
 */
enum class WidthClass {
    Compact,
    Medium,
    Expanded,
    Wide,
    ;

    companion object {
        /**
         * Wide starts where a docked side panel (264–300 dp) still leaves the chat 400 dp beside the rail and the
         * room list, with room to spare; below it the panel floats over the chat.
         */
        private val WIDE_MIN = 1150.dp
        private val EXPANDED_MIN = 1024.dp
        private val MEDIUM_MIN = 600.dp

        fun of(width: Dp): WidthClass = when {
            width >= WIDE_MIN -> Wide
            width >= EXPANDED_MIN -> Expanded
            width >= MEDIUM_MIN -> Medium
            else -> Compact
        }
    }
}

/** The window's [WidthClass], provided at the app's root; Expanded where no window is measured (previews). */
val LocalWidthClass = staticCompositionLocalOf { WidthClass.Expanded }
