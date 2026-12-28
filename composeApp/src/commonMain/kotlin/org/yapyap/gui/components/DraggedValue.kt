package org.yapyap.gui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue

/**
 * A setting as its slider shows it: the dragged value until the drag ends and it is saved, else the saved one, which takes
 * over again when it changes.
 */
class DraggedValue(val shown: Float, val dragging: Boolean, val drag: (Float) -> Unit, val drop: () -> Unit)

@Composable
fun rememberDraggedValue(saved: Double, onSave: (Double) -> Unit): DraggedValue {
    var dragged by remember { mutableStateOf<Float?>(null) }
    LaunchedEffect(saved) { dragged = null }
    return DraggedValue(
        shown = dragged ?: saved.toFloat(),
        dragging = dragged != null,
        drag = { dragged = it },
        drop = { dragged?.let { onSave(it.toDouble()) } },
    )
}
