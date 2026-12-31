package org.yapyap.gui.platform

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.platform.TextToolbar
import kotlinx.coroutines.launch
import platform.UIKit.UIApplication
import platform.UIKit.UIKeyInputProtocol
import platform.UIKit.UIPasteboard
import platform.UIKit.UIView
import platform.UIKit.UIWindow
import platform.UIKit.UIWindowScene
import kotlin.time.Duration.Companion.milliseconds

/** How long a field stays in its place before the keyboard, which moves it, counts as up. */
private val SETTLED_AFTER = 300.milliseconds

@Composable
actual fun Modifier.longPressTextMenu(): Modifier {
    val menu by rememberUpdatedState(LocalTextToolbar.current)
    val scope = rememberCoroutineScope()
    val field = remember { PressedField() }
    return focusRequester(field.focus)
        .onFocusChanged { field.focused = it.hasFocus }
        .onGloballyPositioned { field.place = it }
        .pointerInput(Unit) {
            awaitEachGesture {
                // A press on a button inside the field is consumed by then.
                val down = awaitFirstDown()
                val held = awaitHeld(down) ?: return@awaitEachGesture
                val wasFocused = field.focused
                if (!wasFocused) field.focus.requestFocus()
                var last = held
                while (last.pressed) {
                    last = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == held.id }
                        ?: return@awaitEachGesture
                }
                // The keyboard may move the field from under the finger, which is then over the keyboard.
                val at = if (wasFocused) last.position else held.position
                scope.launch {
                    field.awaitSettled()
                    field.showPaste(menu, at)
                }
            }
        }
}

/**
 * The press once it has lasted for a long press, or null if it ended or moved away first. It watches the events before
 * the field does ([PointerEventPass.Initial]): the field's own long press, which moves the cursor, consumes them.
 */
private suspend fun AwaitPointerEventScope.awaitHeld(down: PointerInputChange): PointerInputChange? {
    var last = down
    val ended = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
        while (last.pressed && (last.position - down.position).getDistance() <= viewConfiguration.touchSlop) {
            last = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id } ?: break
        }
        true
    }
    return if (ended == null) last else null
}

private class PressedField {
    val focus = FocusRequester()
    var focused = false
    var place: LayoutCoordinates? = null

    suspend fun awaitSettled() {
        var at = position()
        var since = withFrameNanos { it }
        while (true) {
            val now = withFrameNanos { it }
            if (position() != at) {
                at = position()
                since = now
            } else if (now - since >= SETTLED_AFTER.inWholeNanoseconds) {
                return
            }
        }
    }

    /** Without text on the clipboard it asks for a menu with nothing in it, to which [FilePasteArea] adds its Paste. */
    fun showPaste(menu: TextToolbar, pressed: Offset) {
        val at = place?.takeIf { it.isAttached }?.localToRoot(pressed) ?: return
        val paste = if (UIPasteboard.generalPasteboard.hasStrings) {
            {
                pasteText()
                menu.hide()
            }
        } else {
            null
        }
        // Compose calls the overload with autofill, so that is the one FilePasteArea adds to.
        menu.showMenu(Rect(at, Size.Zero), onPasteRequested = paste, onAutofillRequested = null)
    }

    private fun position(): Offset? = place?.takeIf { it.isAttached }?.localToRoot(Offset.Zero)
}

/** Types the clipboard's text into the focused field, as the keyboard does: over the selection or at the cursor. */
private fun pasteText() {
    val text = UIPasteboard.generalPasteboard.string ?: return
    UIApplication.sharedApplication.connectedScenes.filterIsInstance<UIWindowScene>()
        .flatMap { it.windows }.filterIsInstance<UIWindow>()
        .firstNotNullOfOrNull(::firstResponder)
        ?.let { it as? UIKeyInputProtocol }
        ?.insertText(text)
}

private fun firstResponder(view: UIView): UIView? =
    if (view.isFirstResponder) view else view.subviews.filterIsInstance<UIView>().firstNotNullOfOrNull(::firstResponder)
