package org.yapyap.gui.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.platform.TextToolbar

/** The text menu's Paste, which Compose offers for text only. */
@Composable
actual fun FilePasteArea(onPaste: PasteFiles?, field: @Composable (Modifier) -> Unit) {
    if (onPaste == null) {
        field(Modifier.longPressTextMenu())
        return
    }
    val paste by rememberUpdatedState(onPaste)
    val textMenu = LocalTextToolbar.current
    val menu = remember(textMenu) { FilePasteToolbar(textMenu) { paste(::readClipboardFiles) } }
    CompositionLocalProvider(LocalTextToolbar provides menu) { field(Modifier.longPressTextMenu()) }
}

private class FilePasteToolbar(private val text: TextToolbar, private val pasteFiles: () -> Unit) : TextToolbar by text {
    override fun showMenu(
        rect: Rect,
        onCopyRequested: (() -> Unit)?,
        onPasteRequested: (() -> Unit)?,
        onCutRequested: (() -> Unit)?,
        onSelectAllRequested: (() -> Unit)?,
        onAutofillRequested: (() -> Unit)?,
    ) = text.showMenu(
        rect, onCopyRequested, onPasteRequested ?: filePaste(), onCutRequested, onSelectAllRequested, onAutofillRequested,
    )

    private fun filePaste(): (() -> Unit)? {
        if (!clipboardHasFiles()) return null
        return {
            pasteFiles()
            hide()
        }
    }
}
