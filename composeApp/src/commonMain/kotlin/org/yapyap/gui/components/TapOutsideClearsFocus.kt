package org.yapyap.gui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import org.yapyap.gui.platform.touchInput

/**
 * On touch, a tap nothing below handled (empty space, not a field, a button or a scroll) drops the focus, which closes
 * the soft keyboard, as Android's own apps do. It listens after every child ([PointerEventPass.Final]), so a tap on a
 * field or a button still reaches it and keeps or moves the focus. On a pointer the focus stays as it is.
 */
@Composable
fun Modifier.tapOutsideClearsFocus(): Modifier {
    if (!touchInput()) return this
    val focusManager = LocalFocusManager.current
    return pointerInput(focusManager) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Final)
            val up = waitForUpOrCancellation(PointerEventPass.Final) ?: return@awaitEachGesture
            if (!up.isConsumed) focusManager.clearFocus()
        }
    }
}

/**
 * A covering layer's tap swallowing: the taps it doesn't use stop here instead of reaching the content beneath. They
 * are taps on empty space, so on touch they drop the focus like [tapOutsideClearsFocus] does, which can't see them.
 */
@Composable
fun Modifier.swallowTaps(): Modifier {
    val focusManager = LocalFocusManager.current
    val touch = touchInput()
    return clickable(interactionSource = null, indication = null) { if (touch) focusManager.clearFocus() }
}
