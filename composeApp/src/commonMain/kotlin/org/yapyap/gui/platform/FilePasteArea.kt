package org.yapyap.gui.platform

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/** Takes pasted files: the function it is given reads them, which may take a while, and throws when it can't. */
typealias PasteFiles = (read: suspend () -> List<LocalFile>) -> Unit

/**
 * Draws [field], a text field that applies the modifier it is given, whose text menu also offers Paste while the
 * clipboard holds files ([clipboardHasFiles]), and which on Android takes the pictures a keyboard inserts. Both go to
 * [onPaste]; with null the field takes text only. Pasting by a key press is left to the field.
 */
@Composable
expect fun FilePasteArea(onPaste: PasteFiles?, field: @Composable (Modifier) -> Unit)
