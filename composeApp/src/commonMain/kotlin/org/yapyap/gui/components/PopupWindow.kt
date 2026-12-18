package org.yapyap.gui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.window.PopupProperties
import kotlin.math.roundToInt

/*
 * On the desktop's Wayland window (a Swing `ComposePanel`) Compose takes the window's size in window units, not
 * pixels, while a popup's anchor and offset are in pixels: with display scaling the window it believes in is a fraction
 * of the real one. A popup that clips to it, or a position provider that keeps a popup inside it, pushes every popup
 * into the window's top-left part. So the app measures the window itself and its popups never clip.
 */

/**
 * The window's size in the pixels a popup's anchor bounds are given in, measured from the app's root layout
 * ([MeasuredWindow]); zero outside it.
 */
val LocalWindowPixels = compositionLocalOf { IntSize.Zero }

/** The size a popup position provider keeps its popup inside: [measured] ([LocalWindowPixels]) when known, else Compose's [reported] one. */
fun popupWindowSize(reported: IntSize, measured: IntSize): IntSize =
    if (measured == IntSize.Zero) reported else measured

/** The app's popup properties: clipping off, so the platform never moves a popup into the window it believes in. */
fun popupProperties(focusable: Boolean): PopupProperties =
    PopupProperties(focusable = focusable, clippingEnabled = false)

/** Fills the window, measures how far it reaches in window pixels, and provides that to [content]'s popups. */
@Composable
fun MeasuredWindow(content: @Composable () -> Unit) {
    var pixels by remember { mutableStateOf(IntSize.Zero) }
    Box(
        Modifier.fillMaxSize().onGloballyPositioned {
            val bounds = it.boundsInWindow()
            val reach = IntSize(bounds.right.roundToInt(), bounds.bottom.roundToInt())
            if (reach != pixels) pixels = reach
        },
    ) {
        CompositionLocalProvider(LocalWindowPixels provides pixels) { content() }
    }
}
