package org.yapyap.gui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.yapyap.gui.theme.yapColors

/**
 * In-window modal scrim (replaces `Dialog` everywhere). Desktop `Dialog` opens a
 * separate, application-modal OS window: the main window can't resize while one is
 * open and the panel sizes itself once. An overlay Box lives in the main window, so
 * window-relative sizing stays live and resizing keeps working.
 *
 * `onDismiss == null` means explicit-dismiss only (recovery key): no scrim-click,
 * Esc or back dismissal. Key handling uses the tunnel phase, so Esc reaches the scrim
 * from any focused child — no focus bookkeeping needed. A back event (Android's back,
 * Esc from outside the overlay) dismisses too, and goes nowhere else while it is shown.
 *
 * Sizing: cards get an EXPLICIT width (`min(window − 32, maxContentWidth)`).
 * `fillMaxWidth() + widthIn(max)` does NOT cap — the fill's min-width wins and the
 * card goes full-bleed. Small cards always pass maxContentWidth; only settings
 * (its own overlay) spans near-full-window.
 */
@Composable
fun ScrimOverlay(
    onDismiss: (() -> Unit)?,
    modifier: Modifier = Modifier,
    maxContentWidth: Dp = Dp.Unspecified,
    contentAlignment: Alignment = Alignment.Center,
    /** Universal Enter-to-confirm: pressing Enter/NumpadEnter fires this when [confirmEnabled]. */
    onConfirm: (() -> Unit)? = null,
    confirmEnabled: Boolean = true,
    content: @Composable () -> Unit,
) {
    BackPressHandler { onDismiss?.invoke() }
    SystemBars(yapColors.scrim, yapColors.scrim)
    BoxWithConstraints(
        modifier.fillMaxSize()
            .background(yapColors.scrim)
            // A scrim tap dismisses, or does nothing: it never reaches the screen beneath.
            .clickable(interactionSource = null, indication = null) { onDismiss?.invoke() }
            .onEnterConfirm(enabled = onConfirm != null && confirmEnabled) { onConfirm?.invoke() }
            .onPreviewKeyEvent { ev ->
                if (onDismiss != null && ev.key == Key.Escape) {
                    onDismiss()
                    true
                } else false
            },
        contentAlignment = contentAlignment,
    ) {
        if (maxContentWidth != Dp.Unspecified) {
            Box(Modifier.width((maxWidth - 32.dp).coerceAtMost(maxContentWidth))) {
                content()
            }
        } else {
            content()
        }
    }
}
