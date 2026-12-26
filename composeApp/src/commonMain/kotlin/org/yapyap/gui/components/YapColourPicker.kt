package org.yapyap.gui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.theme.Hsv
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.hexColour
import org.yapyap.gui.theme.parseHexColour
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.desc_colour_hue
import yapyap.composeapp.generated.resources.desc_colour_shade

private val HUES = (0..6).map { Color.hsv(it * 60f % 360f, 1f, 1f) }
private const val HEX_LENGTH = 7

/**
 * Picks an opaque colour: a square of the shades of one hue, the hues below it, and the colour as `#RRGGBB` text.
 * [onPick] gets every colour on the way while the pointer drags.
 */
@Composable
fun YapColourPicker(colour: Color, onPick: (Color) -> Unit, modifier: Modifier = Modifier) {
    // The position is kept beside the colour: a grey has no hue of its own, and a colour stored as hex is rounded.
    var position by remember { mutableStateOf(Hsv.of(colour)) }
    var typed by remember { mutableStateOf(hexColour(colour)) }
    if (hexColour(position.toColour()) != hexColour(colour)) {
        position = Hsv.of(colour)
        typed = hexColour(colour)
    }

    fun move(to: Hsv) {
        position = to
        typed = hexColour(to.toColour())
        onPick(to.toColour())
    }

    val shade = stringResource(Res.string.desc_colour_shade)
    val hue = stringResource(Res.string.desc_colour_hue)
    Column(modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Canvas(
            Modifier.fillMaxWidth().height(160.dp).clip(RoundedCornerShape(YapRadius.sm))
                .semantics { contentDescription = shade }
                .dragFraction { x, y -> move(position.copy(saturation = x, value = 1 - y)) },
        ) {
            drawRect(Brush.horizontalGradient(listOf(Color.White, Color.hsv(position.hue, 1f, 1f))))
            drawRect(Brush.verticalGradient(listOf(Color.Transparent, Color.Black)))
            thumb(Offset(position.saturation * size.width, (1 - position.value) * size.height), position.toColour())
        }
        Canvas(
            Modifier.fillMaxWidth().height(20.dp).clip(RoundedCornerShape(percent = 50))
                .semantics { contentDescription = hue }
                .dragFraction { x, _ -> move(position.copy(hue = (x * 360f).coerceAtMost(359.9f))) },
        ) {
            drawRect(Brush.horizontalGradient(HUES))
            thumb(Offset(position.hue / 360f * size.width, size.height / 2), Color.hsv(position.hue, 1f, 1f))
        }
        YapTextField(
            value = typed,
            onValueChange = { text ->
                typed = text.trim().take(HEX_LENGTH)
                parseHexColour(typed)?.let {
                    position = Hsv.of(it)
                    onPick(it)
                }
            },
            modifier = Modifier.width(120.dp),
            isError = parseHexColour(typed) == null,
        )
    }
}

/** Reports where the pointer presses and drags, as fractions of the size, kept inside it. */
@Composable
private fun Modifier.dragFraction(onMove: (x: Float, y: Float) -> Unit): Modifier {
    val current by rememberUpdatedState(onMove)
    return pointerInput(Unit) {
        fun report(at: Offset) =
            current((at.x / size.width).coerceIn(0f, 1f), (at.y / size.height).coerceIn(0f, 1f))
        awaitEachGesture {
            val down = awaitFirstDown()
            down.consume()
            report(down.position)
            drag(down.id) {
                it.consume()
                report(it.position)
            }
        }
    }
}

/** The mark of the picked place, kept whole inside the canvas. */
private fun DrawScope.thumb(at: Offset, colour: Color) {
    val radius = 8.dp.toPx()
    val center = Offset(at.x.coerceIn(radius, size.width - radius), at.y.coerceIn(radius, size.height - radius))
    drawCircle(colour, radius, center)
    drawCircle(Color.Black.copy(alpha = 0.4f), radius, center, style = Stroke(3.dp.toPx()))
    drawCircle(Color.White, radius - 1.dp.toPx(), center, style = Stroke(2.dp.toPx()))
}
