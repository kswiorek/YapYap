package org.yapyap.gui.media

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.toSize
import kotlin.math.max
import kotlin.math.pow

private const val MAX_SCALE = 8f
private const val DOUBLE_TAP_SCALE = 2.5f
private const val SCROLL_STEP = 1.2f

/** A key press's zoom step: one press of `+` or `-`. */
const val KEY_ZOOM_STEP = 1.25f

/**
 * The zoom of one piece of media centred in a viewport: its [scale] (1 is fitted, up to 8) and the [offset] of its
 * centre from the viewport's. The offset is kept so the zoomed media never leaves a gap it could cover.
 */
class ZoomState {
    var scale by mutableFloatStateOf(1f)
        private set
    var offset by mutableStateOf(Offset.Zero)
        private set
    private var viewport = Size.Zero
    private var content = Size.Zero

    val isZoomed: Boolean get() = scale > 1f

    private val viewportCentre: Offset get() = Offset(viewport.width / 2, viewport.height / 2)

    /** Zooms by [factor] keeping the viewport point [focus] still; the viewport's centre when null. */
    fun zoomBy(factor: Float, focus: Offset? = null) {
        val next = (scale * factor).coerceIn(1f, MAX_SCALE)
        val fromCentre = focus?.minus(viewportCentre) ?: Offset.Zero
        offset = clamped(fromCentre - (fromCentre - offset) * (next / scale), next)
        scale = next
    }

    fun panBy(delta: Offset) {
        offset = clamped(offset + delta, scale)
    }

    /** A double tap: in to [DOUBLE_TAP_SCALE] at [focus], or back to fitted. */
    fun toggle(focus: Offset) = if (isZoomed) reset() else zoomBy(DOUBLE_TAP_SCALE, focus)

    fun reset() {
        scale = 1f
        offset = Offset.Zero
    }

    /** Whether the viewport point [point] is on the media as it is drawn. */
    fun isOnContent(point: Offset): Boolean {
        val centre = viewportCentre + offset
        val half = Offset(content.width * scale / 2, content.height * scale / 2)
        return Rect(topLeft = centre - half, bottomRight = centre + half).contains(point)
    }

    fun onViewportSize(size: IntSize) {
        viewport = size.toSize()
        offset = clamped(offset, scale)
    }

    fun onContentSize(size: IntSize) {
        content = size.toSize()
        offset = clamped(offset, scale)
    }

    private fun clamped(wanted: Offset, scale: Float): Offset {
        val maxX = max(0f, (content.width * scale - viewport.width) / 2)
        val maxY = max(0f, (content.height * scale - viewport.height) / 2)
        return Offset(wanted.x.coerceIn(-maxX, maxX), wanted.y.coerceIn(-maxY, maxY))
    }
}

/**
 * The viewport of a [zoomed] piece of media: pinch and drag on touch, the scroll wheel and a drag with a pointer, a
 * double tap or click to zoom in or back out. A single tap beside the media at its fitted size is [onTapBeside].
 */
fun Modifier.zoomViewport(state: ZoomState, onTapBeside: () -> Unit): Modifier =
    onSizeChanged(state::onViewportSize)
        .pointerInput(state) {
            detectTransformGestures { centroid, pan, zoom, _ ->
                state.zoomBy(zoom, centroid)
                state.panBy(pan)
            }
        }
        .pointerInput(state, onTapBeside) {
            detectTapGestures(
                onDoubleTap = state::toggle,
                onTap = { if (!state.isZoomed && !state.isOnContent(it)) onTapBeside() },
            )
        }
        .pointerInput(state) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent()
                    if (event.type != PointerEventType.Scroll) continue
                    val change = event.changes.first()
                    val notches = change.scrollDelta.y
                    if (notches == 0f) continue
                    state.zoomBy(SCROLL_STEP.pow(-notches), change.position)
                    change.consume()
                }
            }
        }

/** The media inside a [zoomViewport], drawn at the state's scale and offset. */
fun Modifier.zoomed(state: ZoomState): Modifier =
    onSizeChanged(state::onContentSize).graphicsLayer {
        scaleX = state.scale
        scaleY = state.scale
        translationX = state.offset.x
        translationY = state.offset.y
    }
