package org.yapyap.gui.files

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Copy
import compose.icons.fontawesomeicons.solid.Download
import compose.icons.fontawesomeicons.solid.FolderOpen
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.ContextMenuItem
import org.yapyap.gui.media.mediaKind
import org.yapyap.gui.platform.copyImageToClipboard
import org.yapyap.gui.platform.openFile
import org.yapyap.gui.platform.saveFileCopy
import org.yapyap.orchestrator.file.FileSource
import org.yapyap.protocol.envelopes.MessageAttachment
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.attachment_copy_failed
import yapyap.composeapp.generated.resources.attachment_copy_image
import yapyap.composeapp.generated.resources.attachment_open
import yapyap.composeapp.generated.resources.attachment_open_failed
import yapyap.composeapp.generated.resources.attachment_save_copy
import yapyap.composeapp.generated.resources.attachment_save_failed

/** Opens a file, saves a copy of it or puts a picture on the clipboard; what fails is reported through [onError]. */
class FileActions(
    private val scope: CoroutineScope,
    private val openFailed: String,
    private val saveFailed: String,
    private val copyFailed: String,
    private val onError: (String) -> Unit,
) {
    fun open(source: FileSource, name: String, mimeType: String?) = run(openFailed) { openFile(source, name, mimeType) }

    fun saveCopy(source: FileSource, name: String, mimeType: String?) =
        run(saveFailed) { saveFileCopy(source, name, mimeType) }

    fun copyImage(source: FileSource, name: String, mimeType: String?) =
        run(copyFailed) { copyImageToClipboard(source, name, mimeType) }

    fun open(source: FileSource, attachment: MessageAttachment) = open(source, attachment.fileName, attachment.mimeType)

    fun saveCopy(source: FileSource, attachment: MessageAttachment) =
        saveCopy(source, attachment.fileName, attachment.mimeType)

    fun copyImage(source: FileSource, attachment: MessageAttachment) =
        copyImage(source, attachment.fileName, attachment.mimeType)

    private fun run(failure: String, action: suspend () -> Unit) {
        scope.launch {
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                onError(failure)
            }
        }
    }
}

@Composable
fun rememberFileActions(onError: (String) -> Unit): FileActions {
    val scope = rememberCoroutineScope()
    val openFailed = stringResource(Res.string.attachment_open_failed)
    val saveFailed = stringResource(Res.string.attachment_save_failed)
    val copyFailed = stringResource(Res.string.attachment_copy_failed)
    return remember(scope, openFailed, saveFailed, copyFailed, onError) {
        FileActions(scope, openFailed, saveFailed, copyFailed, onError)
    }
}

/** What an attachment on this device offers in a message's menu: open it, save a copy, and copy a picture. */
@Composable
fun attachmentMenuItems(source: FileSource, attachment: MessageAttachment, actions: FileActions): List<ContextMenuItem> =
    listOfNotNull(
        ContextMenuItem(FontAwesomeIcons.Solid.FolderOpen, stringResource(Res.string.attachment_open)) {
            actions.open(source, attachment)
        },
        ContextMenuItem(FontAwesomeIcons.Solid.Download, stringResource(Res.string.attachment_save_copy)) {
            actions.saveCopy(source, attachment)
        },
        if (mediaKind(attachment.mimeType).isImage) {
            ContextMenuItem(FontAwesomeIcons.Solid.Copy, stringResource(Res.string.attachment_copy_image)) {
                actions.copyImage(source, attachment)
            }
        } else {
            null
        },
    )
