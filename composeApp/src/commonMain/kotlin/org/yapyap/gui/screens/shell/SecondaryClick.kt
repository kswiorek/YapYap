package org.yapyap.gui.screens.shell

import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput

/**
 * Runs [onClick] on a secondary-button press (a mouse's right-click, on any platform). Touch has no secondary
 * button: a touch user reaches the same action through the primary click.
 */
fun Modifier.secondaryClick(onClick: () -> Unit): Modifier = pointerInput(onClick) {
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent()
            if (event.type == PointerEventType.Press && event.buttons.isSecondaryPressed) onClick()
        }
    }
}

/**
 * Calls [onPress] with the pointer position on a secondary-button press (a mouse's right-click), before the content
 * sees it; when it returns true the press is consumed, so a menu of the content's own (a selection's Copy menu) does
 * not open too. Never fires for touch.
 */
fun Modifier.onSecondaryPress(onPress: (Offset) -> Boolean): Modifier = pointerInput(onPress) {
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            if (event.type == PointerEventType.Press && event.buttons.isSecondaryPressed) {
                val change = event.changes.firstOrNull() ?: continue
                if (onPress(change.position)) event.changes.forEach { it.consume() }
            }
        }
    }
}
