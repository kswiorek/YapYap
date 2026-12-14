package org.yapyap.gui.files

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Download
import compose.icons.fontawesomeicons.solid.FolderOpen
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.ContextMenuItem
import org.yapyap.gui.platform.openFile
import org.yapyap.gui.platform.saveFileCopy
import org.yapyap.orchestrator.file.FileSource
import org.yapyap.orchestrator.runtime.message.MessageAttachment
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.attachment_open
import yapyap.composeapp.generated.resources.attachment_open_failed
import yapyap.composeapp.generated.resources.attachment_save_copy
import yapyap.composeapp.generated.resources.attachment_save_failed

/** Opens a file or saves a copy of it; a platform that cannot do either reports through [onError]. */
class FileActions(
    private val scope: CoroutineScope,
    private val openFailed: String,
    private val saveFailed: String,
    private val onError: (String) -> Unit,
) {
    fun open(source: FileSource, name: String, mimeType: String?) = run(openFailed) { openFile(source, name, mimeType) }

    fun saveCopy(source: FileSource, name: String, mimeType: String?) =
        run(saveFailed) { saveFileCopy(source, name, mimeType) }

    fun open(source: FileSource, attachment: MessageAttachment) = open(source, attachment.fileName, attachment.mimeType)

    fun saveCopy(source: FileSource, attachment: MessageAttachment) =
        saveCopy(source, attachment.fileName, attachment.mimeType)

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
    return remember(scope, openFailed, saveFailed, onError) { FileActions(scope, openFailed, saveFailed, onError) }
}

/** What an attachment on this device offers in a message's action sheet: open it, and save a copy. */
@Composable
fun attachmentMenuItems(source: FileSource, attachment: MessageAttachment, actions: FileActions): List<ContextMenuItem> =
    listOf(
        ContextMenuItem(FontAwesomeIcons.Solid.FolderOpen, stringResource(Res.string.attachment_open)) {
            actions.open(source, attachment)
        },
        ContextMenuItem(FontAwesomeIcons.Solid.Download, stringResource(Res.string.attachment_save_copy)) {
            actions.saveCopy(source, attachment)
        },
    )
