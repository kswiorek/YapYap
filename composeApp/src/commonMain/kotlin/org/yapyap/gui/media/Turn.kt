package org.yapyap.gui.media

import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints

/** How far a picture is turned, clockwise from how it is stored or arrived. */
enum class Turn(val degrees: Float) {
    None(0f),
    Quarter(90f),
    Half(180f),
    ThreeQuarters(270f),
    ;

    /** Whether width and height change places. */
    val sideways: Boolean get() = this == Quarter || this == ThreeQuarters

    /** One quarter further, [clockwise] or the other way. */
    fun next(clockwise: Boolean): Turn = entries[(ordinal + if (clockwise) 1 else entries.size - 1) % entries.size]
}

/** Draws the content turned by [turn]. Turned sideways it is measured on its side too, so it keeps its shape and still fits. */
fun Modifier.turned(turn: Turn): Modifier = if (turn == Turn.None) {
    this
} else {
    layout { measurable, constraints ->
        val own = if (turn.sideways) {
            Constraints(constraints.minHeight, constraints.maxHeight, constraints.minWidth, constraints.maxWidth)
        } else {
            constraints
        }
        val content = measurable.measure(own)
        val width = if (turn.sideways) content.height else content.width
        val height = if (turn.sideways) content.width else content.height
        layout(width, height) {
            content.placeWithLayer((width - content.width) / 2, (height - content.height) / 2) {
                rotationZ = turn.degrees
            }
        }
    }
}
