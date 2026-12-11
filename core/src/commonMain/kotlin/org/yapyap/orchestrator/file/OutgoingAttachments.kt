package org.yapyap.orchestrator.file

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.logging.guarded
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.file.io.FileAccess
import org.yapyap.orchestrator.runtime.message.PickedFile
import org.yapyap.orchestrator.runtime.message.SendRefusal
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.FileId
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
 * descriptors nothing references, see [FileDescriptorReader.isReferenced]: superseded profile media
 * is collected by the next boot's pass); [prepare] waits on it internally.
 */
internal interface OutgoingAttachments {
    /** Starts the one startup pass; sends wait for it in [prepare]. */
    fun start(scope: CoroutineScope)

    /** Encoded bytes of [files]' attachments from names/MIME types, before any hashing. */
    fun estimatedEncodedBytes(files: List<PickedFile>): Int

    /**
     * Imports [files] and returns one result per file, in input order. Never throws for unreadable
     * input or a full disk; an unexpected exception becomes [PrepareResult.Refused] with
     * [SendRefusal.SendFailed]. At most `maxConcurrentImports` hash at once, so [onProgress] may be
     * called concurrently from several files — its `index` identifies which one.
     */
    suspend fun prepare(
        files: List<PickedFile>,
        onProgress: (index: Int, hashedBytes: Long, totalBytes: Long) -> Unit,
    ): List<PrepareResult>

    /** The DAG append failed: unpin the attachments and delete what no message references. */
    suspend fun release(attachments: List<DagPayload.Attachment>)

    /** The DAG append succeeded: [attachments] are now referenced, so the unpin no longer deletes. */
    suspend fun confirm(attachments: List<DagPayload.Attachment>)

    /**
     * Starts a push of every file in [fileIds] to every account in [members], each (file, member) pair its
     * own child. A large file just no-ops (pull-only); a push that fails to start is logged, as the
     * receiver's pull path still fetches the file.
     */
    suspend fun startPushes(fileIds: Collection<FileId>, members: Collection<AccountId>)
}

internal sealed interface PrepareResult {
    data class Prepared(val attachment: DagPayload.Attachment) : PrepareResult
    data class Refused(val refusal: SendRefusal) : PrepareResult
}

internal class DefaultOutgoingAttachments(
    private val fileStore: FileStore,
    private val descriptors: FileDescriptorReader,
    private val access: FileAccess,
    private val fileCarrier: FileCarrier,
    private val config: StateFlow<OrchestratorConfig>,
) : OutgoingAttachments {
    private val pins = FilePins()
    private val startupGate = Mutex()
    private val startup = CompletableDeferred<Unit>()

    override fun start(scope: CoroutineScope) {
        scope.launch { runStartupPass() }
    }

    /** One pass: tmp files and descriptors a crash left between import and append, and superseded profile media. */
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

    override fun estimatedEncodedBytes(files: List<PickedFile>): Int =
        files.sumOf {
            DagPayload.Attachment.encodedSizeFor(
                displayFileName(it.fileName),
                displayMimeType(it.mimeType),
                hasPixelSize = it.mediaSize != null,
            )
        }

    override suspend fun prepare(
        files: List<PickedFile>,
        onProgress: (index: Int, hashedBytes: Long, totalBytes: Long) -> Unit,
    ): List<PrepareResult> {
        runStartupPass()
        val preparedGuard = Mutex()
        val prepared = mutableListOf<DagPayload.Attachment>()
        val deferred = mutableListOf<Deferred<PrepareResult>>()
        return try {
            coroutineScope {
                val permits = Semaphore(config.value.maxConcurrentImports)
                files.mapIndexed { index, picked ->
                    async {
                        permits.withPermit {
                            guarded(
                                LogComponent.FILE,
                                LogEvent.FILE_TASK_FAILED,
                                "Importing a picked file failed",
                                mapOf("fileName" to picked.fileName),
                            ) {
                                importPinned(
                                    picked = picked,
                                    onBytes = { hashed, total -> onProgress(index, hashed, total) },
                                    onPinned = { attachment ->
                                        preparedGuard.withLock { prepared += attachment }
                                    },
                                )
                            } ?: PrepareResult.Refused(SendRefusal.SendFailed)
                        }
                    }
                }.also { deferred += it }.awaitAll()
            }
        } catch (e: Exception) {
            // Cancellation included: the caller still expects the pins to be gone.
            releasePrepared(deferred, preparedGuard, prepared)
            throw e
        }
    }

    /**
     * Releases what [prepare] pinned after a failure. Every child is joined first: a child inside
     * the non-cancellable pin block can still record an attachment while the scope is torn down,
     * so the snapshot of [prepared] is only complete once all of them have finished.
     */
    private suspend fun releasePrepared(
        deferred: List<Deferred<PrepareResult>>,
        preparedGuard: Mutex,
        prepared: MutableList<DagPayload.Attachment>,
    ) = withContext(NonCancellable) {
        deferred.forEach { it.join() }
        release(preparedGuard.withLock { prepared.toList() })
    }

    /**
     * Imports [picked] and pins it. A file another send already held may have been deleted by
     * that send's release between our import and our pin: it is imported again then.
     */
    private suspend fun importPinned(
        picked: PickedFile,
        onBytes: (Long, Long) -> Unit,
        onPinned: suspend (DagPayload.Attachment) -> Unit,
    ): PrepareResult {
        val totalBytes = access.size(picked.source) ?: return PrepareResult.Refused(SendRefusal.FileUnreadable)
        repeat(2) {
            var attemptBytes = 0L
            val imported = fileStore.import(
                source = picked.source,
                fileName = displayFileName(picked.fileName),
                mimeType = displayMimeType(picked.mimeType),
                keepCopy = picked.keepCopy,
                onBytes = { bytes ->
                    attemptBytes += bytes
                    onBytes(attemptBytes, totalBytes)
                },
            )
            val descriptor = when (imported) {
                ImportResult.SourceUnreadable -> return PrepareResult.Refused(SendRefusal.FileUnreadable)
                ImportResult.NoSpace -> return PrepareResult.Refused(SendRefusal.NoSpace)
                is ImportResult.Imported -> imported.descriptor
            }
            val attachment = DagPayload.Attachment(
                fileId = descriptor.fileId,
                fileName = descriptor.fileName,
                mimeType = descriptor.mimeType,
                totalBytes = descriptor.totalBytes,
                pixelSize = picked.mediaSize?.let { DagPayload.PixelSize(it.width, it.height) },
            )
            // Pin, re-check and record atomically with respect to cancellation: once pinned, the
            // attachment must be in the cleanup list before the child can be cancelled.
            val kept = withContext(NonCancellable) {
                pins.pin(descriptor.fileId)
                if (descriptors.findById(descriptor.fileId) != null) {
                    onPinned(attachment)
                    true
                } else {
                    pins.unpin(descriptor.fileId)
                    false
                }
            }
            if (kept) return PrepareResult.Prepared(attachment)
        }
        return PrepareResult.Refused(SendRefusal.SendFailed)
    }

    override suspend fun release(attachments: List<DagPayload.Attachment>) {
        for (attachment in attachments) {
            pins.unpin(attachment.fileId) {
                // A message or a profile may already reference the same bytes (an earlier send of this file).
                guarded(
                    LogComponent.FILE,
                    LogEvent.FILE_TASK_FAILED,
                    "Releasing a failed send's attachment failed",
                    mapOf("fileId" to attachment.fileId),
                ) {
                    if (!descriptors.isReferenced(attachment.fileId)) {
                        fileStore.delete(attachment.fileId)
                    }
                }
            }
        }
    }

    override suspend fun confirm(attachments: List<DagPayload.Attachment>) {
        for ((fileId) in attachments) pins.unpin(fileId)
    }

    //TODO [Finishing touches]: consider a push-start concurrency cap for large rooms; §2.6 only requires per-pair children.
    override suspend fun startPushes(fileIds: Collection<FileId>, members: Collection<AccountId>) = coroutineScope {
        for (fileId in fileIds) {
            for (member in members) {
                launch {
                    guarded(
                        LogComponent.FILE,
                        LogEvent.FILE_TASK_FAILED,
                        "Failed to start push; the pull path covers it",
                        mapOf("fileId" to fileId),
                    ) { fileCarrier.pushFile(fileId, member) }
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
