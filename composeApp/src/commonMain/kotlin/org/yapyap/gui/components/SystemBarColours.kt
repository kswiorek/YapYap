package org.yapyap.gui.components

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color

/**
 * What a phone shows behind the status bar and the navigation buttons. The app's content ends at them, so the strips
 * behind them are painted for it, in the colours that [SystemBars] asks for.
 */
class SystemBarColours {
    internal class Asked {
        var top by mutableStateOf<Color?>(null)
        var bottom by mutableStateOf<Color?>(null)
    }

    private val asked = mutableStateListOf<Asked>()
    /** From the first opened to the last, which is over the others. */
    internal val tops: List<Color> get() = asked.mapNotNull { it.top }
    internal val bottoms: List<Color> get() = asked.mapNotNull { it.bottom }

    internal fun add(colours: Asked) {
        asked += colours
    }

    internal fun remove(colours: Asked) {
        asked -= colours
    }
}

val LocalSystemBarColours = staticCompositionLocalOf<SystemBarColours?> { null }

/**
 * Continues a screen into the strips behind the system's bars while it is shown: [top] and [bottom] are the colours it
 * has at its edges, null to leave a strip to what is beneath. What opened last is painted over the others, so a
 * translucent scrim dims the strips as it dims the screen.
 */
@Composable
fun SystemBars(top: Color?, bottom: Color?) {
    val bars = LocalSystemBarColours.current ?: return
    val asked = remember { SystemBarColours.Asked() }
    SideEffect {
        asked.top = top
        asked.bottom = bottom
    }
    DisposableEffect(bars) {
        bars.add(asked)
        onDispose { bars.remove(asked) }
    }
}

/** Paints the strips that [insets] leaves at the top and bottom in the [colours] asked for. */
internal fun Modifier.systemBarStrips(colours: SystemBarColours, insets: WindowInsets): Modifier = drawBehind {
    colours.tops.forEach { drawRect(it, size = Size(size.width, insets.getTop(this).toFloat())) }
    val bottom = insets.getBottom(this).toFloat()
    colours.bottoms.forEach {
        drawRect(it, topLeft = Offset(0f, size.height - bottom), size = Size(size.width, bottom))
    }
}
