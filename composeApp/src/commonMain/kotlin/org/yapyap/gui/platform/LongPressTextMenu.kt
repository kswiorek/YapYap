package org.yapyap.gui.platform

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/**
 * On a text field: opens the text menu with Paste when a long press ends, on iOS, where Compose's own long press only
 * moves the cursor. The other platforms open their menu themselves.
 */
@Composable
expect fun Modifier.longPressTextMenu(): Modifier
