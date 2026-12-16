package org.yapyap.orchestrator.file

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import org.yapyap.orchestrator.file.io.FileAccess
import org.yapyap.orchestrator.metadata.PROFILE_IMAGE_MIME_TYPES
import org.yapyap.orchestrator.runtime.account.ImageRefusal
import org.yapyap.orchestrator.runtime.message.PickedFile
import org.yapyap.orchestrator.runtime.message.SendRefusal
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.MediaEntry
import org.yapyap.protocol.envelopes.MediaRef

/**
 * Turns picked image files into stored files and the [MediaEntry] values that name them: the shared import of
 * account profile images and space media. Each image is checked (an image mime type within the small-file limit),
 * then pinned through [OutgoingAttachments]; [publish] hands the entries to the caller's write and keeps the files
 * only when that write succeeds.
 */
internal class ProfileImageImporter(
    private val attachments: OutgoingAttachments,
    private val fileAccess: FileAccess,
    private val smallFileMaxBytes: StateFlow<Long>,
) {
    /**
     * Imports [replacements] by media key and calls [write] with the entries that name them (none when there is
     * nothing to replace). Returns the refusal when an image is refused: nothing stays pinned and [write] is not
     * called. Returns null once [write] has returned; a [write] that throws releases the imported files and rethrows.
     */
    suspend fun publish(
        replacements: Map<String, PickedFile>,
        write: suspend (List<MediaEntry>) -> Unit,
    ): ImageRefusal? {
        val imported = when (val result = import(replacements)) {
            is ImageImport.Refused -> return result.reason
            is ImageImport.Done -> result
        }
        try {
            write(imported.entries)
        } catch (e: Exception) {
            releasePinned(imported.prepared)
            throw e
        }
        withContext(NonCancellable) { attachments.confirm(imported.prepared) }
        return null
    }

    private suspend fun import(files: Map<String, PickedFile>): ImageImport {
        files.values.forEach { file -> refusalOf(file)?.let { return ImageImport.Refused(it) } }
        if (files.isEmpty()) return ImageImport.Done(emptyList(), emptyList())
        val keys = files.keys.toList()
        val results = attachments.prepare(keys.map { files.getValue(it) }) { _, _, _ -> }
        val prepared = results.filterIsInstance<PrepareResult.Prepared>().map { it.attachment }
        results.filterIsInstance<PrepareResult.Refused>().firstOrNull()?.let { failure ->
            releasePinned(prepared)
            return ImageImport.Refused(
                when (failure.refusal) {
                    SendRefusal.NoSpace -> ImageRefusal.NoSpace
                    SendRefusal.FileUnreadable, SendRefusal.SendFailed, SendRefusal.NotMember,
                    SendRefusal.TooLarge, SendRefusal.HistoryIncomplete, SendRefusal.NotPermitted ->
                        ImageRefusal.Unreadable
                },
            )
        }
        val entries = keys.zip(prepared) { key, attachment ->
            val mimeType = attachment.mimeType
            if (mimeType == null) {
                releasePinned(prepared)
                return ImageImport.Refused(ImageRefusal.Unreadable)
            }
            MediaEntry(key, MediaRef(attachment.fileId, mimeType, attachment.totalBytes, attachment.pixelSize))
        }
        return ImageImport.Done(prepared, entries)
    }

    private suspend fun releasePinned(prepared: List<DagPayload.Attachment>) =
        withContext(NonCancellable) { attachments.release(prepared) }

    private suspend fun refusalOf(file: PickedFile): ImageRefusal? {
        if (file.mimeType !in PROFILE_IMAGE_MIME_TYPES) return ImageRefusal.Unreadable
        val size = fileAccess.size(file.source) ?: return ImageRefusal.Unreadable
        return ImageRefusal.TooLarge.takeIf { size > smallFileMaxBytes.value }
    }
}

/** The outcome of [ProfileImageImporter]'s import step. */
private sealed interface ImageImport {
    /** Every file is pinned; [entries] name them in the order of the files given. */
    class Done(val prepared: List<DagPayload.Attachment>, val entries: List<MediaEntry>) : ImageImport

    class Refused(val reason: ImageRefusal) : ImageImport
}
