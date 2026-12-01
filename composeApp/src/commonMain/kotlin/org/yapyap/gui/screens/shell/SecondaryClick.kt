package org.yapyap.gui.screens.shell

import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset

/**
 * Runs [onClick] on secondary-button press (desktop right-click); touch/long-press
 * users get the same action via the primary click path. No-op on platforms with
 * no secondary button (mobile stubs until mobile input lands).
 */
expect fun Modifier.secondaryClick(onClick: () -> Unit): Modifier

/**
 * Calls [onPress] with the pointer position on a secondary-button press (desktop right-click),
 * before the content sees it; when it returns true the press is consumed, so a menu of the
 * content's own (a selection's Copy menu) does not open too. No-op without a secondary button.
 */
expect fun Modifier.onSecondaryPress(onPress: (Offset) -> Boolean): Modifier
