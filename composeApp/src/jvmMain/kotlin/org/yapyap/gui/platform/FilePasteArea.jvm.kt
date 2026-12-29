@file:OptIn(ExperimentalFoundationApi::class)

package org.yapyap.gui.platform

import androidx.compose.foundation.ContextMenuState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.text.LocalTextContextMenu
import androidx.compose.foundation.text.TextContextMenu
import androidx.compose.foundation.text.TextContextMenu.TextManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier

/** The right-click menu's Paste, which Compose offers for text only. */
@Composable
actual fun FilePasteArea(onPaste: PasteFiles?, field: @Composable (Modifier) -> Unit) {
    if (onPaste == null) {
        field(Modifier)
        return
    }
    val paste by rememberUpdatedState(onPaste)
    val textMenu = LocalTextContextMenu.current
    val menu = remember(textMenu) { FilePasteMenu(textMenu) { paste(::readClipboardFiles) } }
    CompositionLocalProvider(LocalTextContextMenu provides menu) { field(Modifier) }
}

private class FilePasteMenu(private val textMenu: TextContextMenu, private val pasteFiles: () -> Unit) : TextContextMenu {
    @Composable
    override fun Area(textManager: TextManager, state: ContextMenuState, content: @Composable () -> Unit) =
        textMenu.Area(remember(textManager) { FilePasting(textManager) }, state, content)

    private inner class FilePasting(private val text: TextManager) : TextManager by text {
        override val paste: (() -> Unit)? get() = if (clipboardHasFiles()) pasteFiles else text.paste
    }
}
