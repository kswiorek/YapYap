package org.yapyap.gui.components

import androidx.compose.material3.Slider
import androidx.compose.material3.SliderColors
import androidx.compose.material3.SliderDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.theme.yapColors
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.call_volume_percent
import kotlin.math.roundToInt

/**
 * How loud a slider at [position], 0 to 1, plays: as it came (1) in the middle, silent on the left and [max] on the right, so
 * that a high [max] leaves the usual volumes as easy to set. In whole percents, as it is shown.
 */
fun gainAt(position: Float, max: Double): Double {
    val gain = if (position <= 0.5f) position * 2.0 else 1.0 + (position - 0.5) * 2 * (max - 1.0)
    return (gain * 100).roundToInt() / 100.0
}

/** The slider position of [gain], [gainAt]'s inverse. */
fun gainPosition(gain: Double, max: Double): Float =
    (if (gain <= 1.0) gain / 2 else 0.5 + (gain - 1.0) / (max - 1.0) / 2).toFloat().coerceIn(0f, 1f)

/** A volume being set on a slider: its position there ([gainAt]), and [percent] as shown beside it. */
class DraggedGain(val position: DraggedValue, max: Double) {
    val percent: Int = (gainAt(position.shown, max) * 100).roundToInt()
}

@Composable
fun rememberDraggedGain(saved: Double, max: Double, onSave: (Double) -> Unit): DraggedGain =
    DraggedGain(rememberDraggedValue(gainPosition(saved, max).toDouble()) { onSave(gainAt(it.toFloat(), max)) }, max)

/** A slider for [gain]. */
@Composable
fun GainSlider(gain: DraggedGain, modifier: Modifier = Modifier) {
    Slider(
        value = gain.position.shown,
        onValueChange = gain.position.drag,
        onValueChangeFinished = gain.position.drop,
        colors = volumeSliderColors(),
        modifier = modifier.readAsPercent(gain.percent),
    )
}

/** Has a screen reader say [percent] in place of the slider's position. */
@Composable
fun Modifier.readAsPercent(percent: Int): Modifier {
    val read = stringResource(Res.string.call_volume_percent, percent)
    return semantics { stateDescription = read }
}

/** The colors of a slider that sets a volume. */
@Composable
fun volumeSliderColors(): SliderColors = SliderDefaults.colors(
    thumbColor = yapColors.brand,
    activeTrackColor = yapColors.brand,
    inactiveTrackColor = yapColors.borderNormal,
    activeTickColor = yapColors.onBrand,
    inactiveTickColor = yapColors.iconDefault,
)
