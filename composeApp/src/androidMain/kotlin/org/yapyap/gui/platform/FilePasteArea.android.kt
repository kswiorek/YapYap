@file:OptIn(ExperimentalComposeUiApi::class)

package org.yapyap.gui.platform

import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.compose.foundation.text.contextmenu.builder.item
import androidx.compose.foundation.text.contextmenu.modifier.appendTextContextMenuComponents
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.res.stringResource
import androidx.core.view.inputmethod.EditorInfoCompat
import androidx.core.view.inputmethod.InputConnectionCompat
import androidx.core.view.inputmethod.InputContentInfoCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private data object PasteFilesItem

/** The text menu's Paste, which Compose offers for text only, and the pictures a keyboard inserts. */
@Composable
actual fun FilePasteArea(onPaste: PasteFiles?, field: @Composable (Modifier) -> Unit) {
    if (onPaste == null) {
        field(Modifier)
        return
    }
    val paste by rememberUpdatedState(onPaste)
    val label = stringResource(android.R.string.paste)
    val takingPictures = remember {
        PlatformTextInputInterceptor { request, next -> next.startInputMethod(PictureInput(request) { paste(it) }) }
    }
    InterceptPlatformTextInput(takingPictures) {
        field(
            Modifier.appendTextContextMenuComponents {
                if (clipboardHasFiles()) {
                    item(PasteFilesItem, label) {
                        paste(::readClipboardFiles)
                        close()
                    }
                }
            },
        )
    }
}

/** [text]'s input, which also tells the keyboard that it takes pictures, and hands those to [onPaste]. */
private class PictureInput(
    private val text: PlatformTextInputMethodRequest,
    private val onPaste: PasteFiles,
) : PlatformTextInputMethodRequest {
    override fun createInputConnection(outAttributes: EditorInfo): InputConnection {
        val connection = text.createInputConnection(outAttributes)
        EditorInfoCompat.setContentMimeTypes(outAttributes, arrayOf(ANY_IMAGE))
        // The variant that isn't deprecated reports to a listener of the whole view, not of this field.
        @Suppress("DEPRECATION")
        return InputConnectionCompat.createWrapper(connection, outAttributes) { content, flags, _ -> take(content, flags) }
    }

    private fun take(content: InputContentInfoCompat, flags: Int): Boolean {
        if (!content.description.hasMimeType(ANY_IMAGE)) return false
        val granted = flags and InputConnectionCompat.INPUT_CONTENT_GRANT_READ_URI_PERMISSION != 0
        onPaste {
            if (granted) content.requestPermission()
            try {
                withContext(Dispatchers.IO) { listOf(PastedPictures.take(content.contentUri)) }
            } finally {
                if (granted) content.releasePermission()
            }
        }
        return true
    }
}
