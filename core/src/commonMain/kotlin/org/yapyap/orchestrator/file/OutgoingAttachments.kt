package org.yapyap.orchestrator.file

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.logging.guarded
import org.yapyap.orchestrator.file.io.FileAccess
import org.yapyap.orchestrator.runtime.message.PickedFile
import org.yapyap.orchestrator.runtime.message.SendRefusal
import org.yapyap.orchestrator.store.MessageRepository
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MAX_FILE_NAME_BYTES
import org.yapyap.protocol.MAX_FILE_NAME_CHARS
import org.yapyap.protocol.MAX_MIME_TYPE_BYTES
import org.yapyap.protocol.MAX_MIME_TYPE_CHARS
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.routing.file.port.FileCarrier

/**
 * Manages the lifecycle of an outgoing message's attachments: import, classification and starting
 * pushes (design §10, §12). `DefaultMessagingService` delegates to it instead of touching
 * `FileStore` or `FileCarrier`.
 *
 * Every imported file is pinned ([FilePins]) from import until [confirm] or [release]. Only the
 * last unpin of a file deletes its descriptor and bytes, and only when no message references it,
 * so a concurrent send of the same file keeps it. [start] runs the one startup pass (tmp files and
 * descriptors no message references); [prepare] waits on it internally.
 */
internal interface OutgoingAttachments {
    /** Starts the one startup pass; sends wait for it in [prepare]. */
    fun start(scope: CoroutineScope)

    /**
     * Imports [files] and returns their attachments, or the refusal. Never throws for unreadable
     * input or a full disk. On a refusal, an exception or cancellation, the descriptors this call
     * pinned are released before it returns.
     */
    suspend fun prepare(
        files: List<PickedFile>,
        onProgress: (hashedBytes: Long, totalBytes: Long) -> Unit,
    ): PrepareResult

    /** The DAG append failed: unpin the attachments and delete what no message references. */
    suspend fun release(attachments: List<DagPayload.Attachment>)

    /** The DAG append succeeded: [attachments] are now referenced, so the unpin no longer deletes. */
    suspend fun confirm(attachments: List<DagPayload.Attachment>)

    /** Start per-device pushes of [attachments] to [members]; a large file just no-ops (pull-only). */
    suspend fun startPushes(attachments: List<DagPayload.Attachment>, members: Collection<AccountId>)
}

internal sealed interface PrepareResult {
    data class Ready(val attachments: List<DagPayload.Attachment>) : PrepareResult
    data class Refused(val refusal: SendRefusal) : PrepareResult
}

internal class DefaultOutgoingAttachments(
    private val fileStore: FileStore,
    private val descriptors: FileDescriptorReader,
    private val access: FileAccess,
    private val fileCarrier: FileCarrier,
    private val messages: MessageRepository,
) : OutgoingAttachments {
    private val pins = FilePins()
    private val startupGate = Mutex()
    private val startup = CompletableDeferred<Unit>()

    override fun start(scope: CoroutineScope) {
        scope.launch { runStartupPass() }
    }

    /** One pass: tmp files and descriptors a crash left between import and append. */
    private suspend fun runStartupPass() = startupGate.withLock {
        if (startup.isCompleted) return@withLock
        guarded(
            LogComponent.FILE,
            LogEvent.FILE_TASK_FAILED,
            "Failed to clean partial copies on start",
        ) { fileStore.cleanTmp() }
        val unreferenced = guarded(
            LogComponent.FILE,
            LogEvent.FILE_TASK_FAILED,
            "Failed to read unreferenced imported files",
        ) { descriptors.unreferenced() }.orEmpty()
        for (descriptor in unreferenced) {
            guarded(
                LogComponent.FILE,
                LogEvent.FILE_TASK_FAILED,
                "Failed to delete an unreferenced imported file",
                mapOf("fileId" to descriptor.fileId),
            ) { fileStore.delete(descriptor.fileId) }
        }
        // Only a completed pass closes the gate: cancellation leaves it for the next prepare.
        startup.complete(Unit)
    }

    override suspend fun prepare(
        files: List<PickedFile>,
        onProgress: (hashedBytes: Long, totalBytes: Long) -> Unit,
    ): PrepareResult {
        runStartupPass()
        val sizes = files.map { access.size(it.source) ?: return PrepareResult.Refused(SendRefusal.FileUnreadable) }
        val totalBytes = sizes.sum()
        var hashedBytes = 0L
        val attachments = mutableListOf<DagPayload.Attachment>()
        var ready = false
        try {
            for (picked in files) { //TODO [File cleanup]: async loop? Breaks if one of multiple is refused, return those whih are fine, the rest can error out in gui
                val base = hashedBytes
                val descriptor = when (val pinned = importPinned(picked) { bytes ->
                    hashedBytes = base + bytes
                    onProgress(hashedBytes, totalBytes)
                }) {
                    is Pinned.Held -> pinned.descriptor
                    is Pinned.Refused -> return PrepareResult.Refused(pinned.refusal)
                }
                attachments += DagPayload.Attachment(
                    fileId = descriptor.fileId,
                    fileName = descriptor.fileName,
                    mimeType = descriptor.mimeType,
                    totalBytes = descriptor.totalBytes,
                )
            }
            ready = true
            return PrepareResult.Ready(attachments)
        } finally {
            if (!ready) withContext(NonCancellable) { release(attachments) }
        }
    }

    private sealed interface Pinned {
        data class Held(val descriptor: FileDescriptor) : Pinned
        data class Refused(val refusal: SendRefusal) : Pinned
    }

    /**
     * Imports [picked] and pins it. A file another send already held may have been deleted by
     * that send's release between our import and our pin: it is imported again then.
     */
    private suspend fun importPinned(picked: PickedFile, onBytes: (Long) -> Unit): Pinned {
        repeat(2) {
            var attemptBytes = 0L
            val imported = fileStore.import(
                source = picked.source,
                fileName = displayFileName(picked.fileName),
                mimeType = displayMimeType(picked.mimeType),
                keepCopy = picked.keepCopy,
                onBytes = { bytes ->
                    attemptBytes += bytes
                    onBytes(attemptBytes)
                },
            )
            val descriptor = when (imported) {
                ImportResult.SourceUnreadable -> return Pinned.Refused(SendRefusal.FileUnreadable)
                ImportResult.NoSpace -> return Pinned.Refused(SendRefusal.NoSpace)
                is ImportResult.Imported -> imported.descriptor
            }
            pins.pin(descriptor.fileId)
            if (descriptors.findById(descriptor.fileId) != null) return Pinned.Held(descriptor)
            pins.unpin(descriptor.fileId)
        }
        return Pinned.Refused(SendRefusal.SendFailed)
    }

    override suspend fun release(attachments: List<DagPayload.Attachment>) {
        for (attachment in attachments) {
            pins.unpin(attachment.fileId) {
                // A message may already reference the same bytes (an earlier send of this file).
                guarded(
                    LogComponent.FILE,
                    LogEvent.FILE_TASK_FAILED,
                    "Releasing a failed send's attachment failed",
                    mapOf("fileId" to attachment.fileId),
                ) {
                    if (messages.findMessageIdsByFileId(attachment.fileId).isEmpty()) {
                        fileStore.delete(attachment.fileId)
                    }
                }
            }
        }
    }

    override suspend fun confirm(attachments: List<DagPayload.Attachment>) {
        for ((fileId) in attachments) pins.unpin(fileId)
    }

    /**
     * A push that fails to start is logged: the receiver's pull path still fetches the file.
     * Each (file, member) pair is its own child; the text has already been fanned out by the caller.
     */
    //TODO [File cleanup]: consider a push-start concurrency cap for large rooms; §2.6 only requires per-pair children.
    override suspend fun startPushes(
        attachments: List<DagPayload.Attachment>,
        members: Collection<AccountId>,
    ) = coroutineScope {
        for (attachment in attachments) {
            for (member in members) {
                launch {
                    guarded(
                        LogComponent.FILE,
                        LogEvent.FILE_TASK_FAILED,
                        "Failed to start push; the pull path covers it",
                        mapOf("fileId" to attachment.fileId),
                    ) { fileCarrier.pushFile(attachment.fileId, member) }
                }
            }
        }
    }

    internal companion object {
        /**
         * The name as it travels in the attachment (design §3): trimmed to the shared caps
         * ([MAX_FILE_NAME_CHARS] characters, [MAX_FILE_NAME_BYTES] UTF-8 bytes) before the import
         * hashes anything, keeping the extension where it fits. A blank name becomes "file".
         */
        fun displayFileName(name: String): String {
            val trimmed = name.trim().ifEmpty { "file" }
            if (fits(trimmed, MAX_FILE_NAME_CHARS, MAX_FILE_NAME_BYTES)) return trimmed
            val dot = trimmed.lastIndexOf('.')
            val ext = if (dot > 0 && trimmed.length - dot <= 16) trimmed.substring(dot) else ""
            var stem = trimmed.substring(0, trimmed.length - ext.length)
            while (stem.isNotEmpty() && !fits(stem + ext, MAX_FILE_NAME_CHARS, MAX_FILE_NAME_BYTES)) {
                stem = stem.dropLast(1)
                // Never leave half of a surrogate pair at the end.
                if (stem.isNotEmpty() && stem.last().isHighSurrogate()) stem = stem.dropLast(1)
            }
            return (stem.trimEnd() + ext).ifBlank { "file" }
        }

        /** A MIME type that would fail the attachment's caps (blank, too long) is dropped. */
        fun displayMimeType(mimeType: String?): String? =
            mimeType?.trim()?.takeIf { it.isNotEmpty() && fits(it, MAX_MIME_TYPE_CHARS, MAX_MIME_TYPE_BYTES) }

        private fun fits(value: String, maxChars: Int, maxBytes: Int): Boolean =
            value.length <= maxChars && value.encodeToByteArray().size <= maxBytes
    }
}
