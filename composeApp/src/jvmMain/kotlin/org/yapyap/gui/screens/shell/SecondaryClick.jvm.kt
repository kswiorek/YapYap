package org.yapyap.gui.screens.shell

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput

@OptIn(ExperimentalComposeUiApi::class)
actual fun Modifier.secondaryClick(onClick: () -> Unit): Modifier = pointerInput(onClick) {
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent()
            if (event.type == PointerEventType.Press &&
                event.button == PointerButton.Secondary
            ) {
                onClick()
            }
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
actual fun Modifier.onSecondaryPress(onPress: (Offset) -> Boolean): Modifier = pointerInput(onPress) {
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            if (event.type == PointerEventType.Press && event.button == PointerButton.Secondary) {
                val change = event.changes.firstOrNull() ?: continue
                if (onPress(change.position)) event.changes.forEach { it.consume() }
            }
        }
    }
}
