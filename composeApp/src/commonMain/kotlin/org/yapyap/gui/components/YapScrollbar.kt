package org.yapyap.gui.components

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/**
 * A vertical scrollbar for a lazy list, drawn where the pointer can drag it (the desktop). Touch platforms
 * scroll by swiping and draw nothing.
 */
@Composable
expect fun YapScrollbar(state: LazyListState, modifier: Modifier = Modifier)
