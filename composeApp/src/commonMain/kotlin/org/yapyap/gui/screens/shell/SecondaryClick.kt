package org.yapyap.gui.screens.shell

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput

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

/**
 * Calls [onLongPress] on a touch long-press anywhere on the content, its links, name and chips included. The press is
 * not consumed, so a tap still reaches them, and a scroll cancels it; once it fires the rest of the gesture is
 * consumed before the children see it, so the one under the finger takes no click on release. [onDown] runs as the
 * press begins, before the children see it (the text under it records its link then). The pointer input restarts
 * when [key] changes.
 */
fun Modifier.onTouchLongPress(key: Any?, onDown: () -> Unit = {}, onLongPress: () -> Unit): Modifier =
    pointerInput(key) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            onDown()
            // The children see this press first and may consume it (a link, a name): wait it out, so only a later
            // consumption (a scroll) cancels the long-press.
            awaitPointerEvent(PointerEventPass.Main)
            if (down.type != PointerType.Touch || awaitLongPressOrCancellation(down.id) == null) return@awaitEachGesture
            onLongPress()
            do {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                event.changes.forEach { it.consume() }
            } while (event.changes.any { it.pressed })
        }
    }
