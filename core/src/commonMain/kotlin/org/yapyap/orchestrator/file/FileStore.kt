package org.yapyap.orchestrator.file

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.io.IOException
import kotlinx.io.files.Path
import org.yapyap.crypto.primitives.CryptoProvider
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.logging.guarded
import org.yapyap.orchestrator.file.io.AppendHandle
import org.yapyap.orchestrator.file.io.FileAccess
import org.yapyap.orchestrator.file.io.PositionedHandle
import org.yapyap.protocol.FileId
import org.yapyap.protocol.blockSizeFor
import org.yapyap.routing.file.port.FileManifest
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** Outcome of [FileStore.import]. */
internal sealed interface ImportResult {
    data class Imported(val descriptor: FileDescriptor) : ImportResult

    /** The source is missing, unreadable, or ended before its size. */
    data object SourceUnreadable : ImportResult

    /** Not enough free space in the store directory for the copy. */
    data object NoSpace : ImportResult
}

/**
 * Permanent attachment store (design §10).
 *
 * - COPY: bytes live under the store dir as `<fileId hex>`, hashed in the same pass as the
 *   copy. Survives the original being deleted; [delete] removes its bytes, [markDeleted] keeps
 *   the descriptor as a marker after removing them.
 * - REFERENCE: the original stays in place and is hashed in place, typed as a local path or a
 *   content URI (never sniffed). [delete]/[markDeleted] only touch its descriptor. A moved,
 *   deleted or edited original is caught by the block check while serving and marked SOURCE_LOST.
 */
internal interface FileStore {
    /** [onBytes] reports each run of bytes hashed, for progress. */
    suspend fun import(
        source: FileSource,
        fileName: String,
        mimeType: String?,
        keepCopy: Boolean,
        onBytes: (Long) -> Unit = {},
    ): ImportResult

    suspend fun markSourceLost(fileId: FileId)

    /**
     * True when [fileId] is HELD and its bytes can still be read. A HELD descriptor whose bytes
     * are gone (a copy removed by hand, a moved original) is marked SOURCE_LOST first, so it can be
     * fetched again.
     */
    suspend fun verifyHeld(fileId: FileId): Boolean

    /**
     * Completes a receive: moves [part] to the store's final path, fsyncs the directory and
     * records the COPY descriptor. A missing [part] with the final file present completes too.
     * False when neither exists.
     */
    suspend fun adoptReceived(part: Path, manifest: FileManifest): Boolean

    /**
     * Removes [fileId]'s descriptor and, for a COPY, its bytes. A REFERENCE's original is never
     * touched. The descriptor goes SOURCE_LOST first, so a failed delete leaves a row the send
     * path's startup pass retries.
     */
    suspend fun delete(fileId: FileId)

    /**
     * The user deleted [fileId]: the descriptor stays as a DELETED marker, and a COPY loses its
     * bytes. A REFERENCE's original is never touched.
     */
    suspend fun markDeleted(fileId: FileId)

    /** Removes a DELETED marker so the user's download click can fetch the file again. */
    suspend fun clearDeleted(fileId: FileId)

    /** Delete partial copies left by imports a previous run did not finish. */
    suspend fun cleanTmp()

    /**
     * Delete store-dir copies no descriptor references: an import that crashed between the move
     * into place and its row. Only the startup repair calls this, after its own adoption pass.
     */
    suspend fun deleteOrphanCopies()
}

internal class DefaultFileStore(
    private val descriptors: FileDescriptorStore,
    private val crypto: CryptoProvider,
    private val files: FileAccess,
    private val storeDirectory: Path,
    private val clock: Clock = Clock.System,
) : FileStore {
    override suspend fun import(
        source: FileSource,
        fileName: String,
        mimeType: String?,
        keepCopy: Boolean,
        onBytes: (Long) -> Unit,
    ): ImportResult {
        require(fileName.isNotBlank()) { "fileName must not be blank" }
        val totalBytes = files.size(source) ?: return ImportResult.SourceUnreadable
        val picked = Picked(source, fileName, mimeType, totalBytes, blockSizeFor(totalBytes), onBytes)
        return if (keepCopy) importCopy(picked) else importReference(picked)
    }

    /**
     * Hash in place. A SOURCE_LOST or DELETED descriptor whose bytes these are (same `fileId`)
     * takes the picked file as its new home and becomes a REFERENCE, also when it was a lost
     * COPY: a copy's bytes only ever lived inside the store.
     */
    private suspend fun importReference(picked: Picked): ImportResult {
        val hashes = hashSource(picked, writeTo = null) ?: return ImportResult.SourceUnreadable
        val fileId = FileIds.fileIdForBlocks(crypto, picked.totalBytes, picked.blockSize, hashes)
        val now = clock.now()
        val existing = descriptors.findById(fileId)
        val reference = picked.descriptor(fileId, hashes, FileStorage.REFERENCE, picked.source, existing, now)
        return when {
            existing == null -> {
                descriptors.upsert(reference)
                ImportResult.Imported(reference)
            }

            existing.status == FileDescriptorStatus.SOURCE_LOST ||
                    existing.status == FileDescriptorStatus.DELETED -> {
                descriptors.markHeld(reference)
                ImportResult.Imported(reference)
            }

            else -> ImportResult.Imported(existing)
        }
    }

    /**
     * Hash while copying into a tmp file, then move it into place under its `fileId`. An existing
     * REFERENCE is upgraded to COPY and a lost COPY is restored from the tmp, which holds the
     * verified bytes. The tmp is deleted on every other path, cancellation included.
     */
    private suspend fun importCopy(picked: Picked): ImportResult {
        files.createDirectories(storeDirectory)
        if (files.freeSpaceBytes(storeDirectory) < picked.totalBytes) return ImportResult.NoSpace
        val tmp = Path(storeDirectory.toString(), "$TMP_PREFIX${Uuid.random()}")
        var moved = false
        try {
            val hashes = hashSource(picked, writeTo = tmp) ?: return ImportResult.SourceUnreadable
            val fileId = FileIds.fileIdForBlocks(crypto, picked.totalBytes, picked.blockSize, hashes)
            val now = clock.now()
            val existing = descriptors.findById(fileId)
            if (existing?.storage == FileStorage.COPY && existing.status == FileDescriptorStatus.HELD) {
                return ImportResult.Imported(existing)
            }
            val final = finalPath(fileId)
            files.move(tmp, final)
            moved = true
            files.syncDirectory(final)
            val copy = picked.descriptor(
                fileId, hashes, FileStorage.COPY, FileSource.LocalPath(final), existing, now,
            )
            if (existing == null) {
                descriptors.upsert(copy)
                return ImportResult.Imported(copy)
            }
            descriptors.markHeld(copy)
            return ImportResult.Imported(copy)
        } finally {
            if (!moved) withContext(NonCancellable) { files.delete(tmp) }
        }
    }

    override suspend fun markSourceLost(fileId: FileId) {
        // Guarded transition: a DELETED marker must never turn back into "merely missing".
        descriptors.markSourceLost(fileId)
    }

    override suspend fun verifyHeld(fileId: FileId): Boolean {
        val descriptor = descriptors.findById(fileId) ?: return false
        if (descriptor.status != FileDescriptorStatus.HELD) return false
        if (files.size(descriptor.source) != null) return true
        descriptors.markSourceLost(fileId)
        return false
    }

    override suspend fun adoptReceived(part: Path, manifest: FileManifest): Boolean {
        val final = finalPath(manifest.fileId)
        val existing = descriptors.findById(manifest.fileId)
        // A receive racing a user delete must not un-delete the file.
        if (existing?.status == FileDescriptorStatus.DELETED) {
            files.delete(final)
            return false
        }
        if (files.exists(part)) {
            files.createDirectories(storeDirectory)
            files.move(part, final)
        } else if (!files.exists(final)) {
            return false
        }
        files.syncDirectory(final)
        val now = clock.now()
        descriptors.upsert(
            FileDescriptor(
                fileId = manifest.fileId,
                fileName = manifest.fileName,
                mimeType = manifest.mimeType,
                totalBytes = manifest.totalBytes,
                blockSize = manifest.blockSize,
                blockHashes = manifest.blockHashes,
                storage = FileStorage.COPY,
                source = FileSource.LocalPath(final),
                status = FileDescriptorStatus.HELD,
                createdAt = existing?.createdAt ?: now,
            ),
        )
        return true
    }

    override suspend fun delete(fileId: FileId) {
        val descriptor = descriptors.findById(fileId) ?: return
        // A user delete is undone only by [clearDeleted], never by a send release.
        if (descriptor.status == FileDescriptorStatus.DELETED) return
        // Stop serving first: a failed bytes or row delete leaves a SOURCE_LOST descriptor for the
        // retry instead of a HELD one whose file is gone.
        descriptors.setStatus(fileId, FileDescriptorStatus.SOURCE_LOST)
        if (descriptor.storage == FileStorage.COPY) {
            files.delete(finalPath(fileId))
        }
        descriptors.deleteById(fileId)
    }

    override suspend fun markDeleted(fileId: FileId) {
        val descriptor = descriptors.findById(fileId) ?: return
        // DELETED first: every later fetch is blocked even if the bytes deletion has to be retried.
        descriptors.setStatus(fileId, FileDescriptorStatus.DELETED)
        if (descriptor.storage == FileStorage.COPY) {
            // The startup repair retries the bytes; a disk error must not skip deleteFile's cancel/row steps.
            guarded(
                LogComponent.FILE,
                LogEvent.FILE_TASK_FAILED,
                "Failed to delete copy bytes; recovery will retry",
                mapOf("fileId" to fileId),
            ) { files.delete(finalPath(fileId)) }
        }
    }

    override suspend fun clearDeleted(fileId: FileId) {
        val descriptor = descriptors.findById(fileId) ?: return
        if (descriptor.status != FileDescriptorStatus.DELETED) return
        if (descriptor.storage == FileStorage.COPY) {
            files.delete(finalPath(fileId))
        }
        descriptors.deleteById(fileId)
    }

    /** The store's final path for one `fileId`; the only place the layout's file name is built. */
    private fun finalPath(fileId: FileId) = Path(storeDirectory.toString(), fileId.value)

    override suspend fun cleanTmp() = files.cleanTmpFiles(storeDirectory, TMP_PREFIX)

    override suspend fun deleteOrphanCopies() {
        for (name in files.listFileNames(storeDirectory)) {
            val fileId = runCatching { FileId(name) }.getOrNull() ?: continue
            if (descriptors.findById(fileId) == null) {
                files.delete(Path(storeDirectory.toString(), name))
            }
        }
    }

    /**
     * Block hashes of the source, written to [writeTo] on the way when given. Null when the
     * source cannot be opened or read to its size. Write failures propagate.
     */
    private suspend fun hashSource(picked: Picked, writeTo: Path?): List<ByteArray>? {
        val writer: AppendHandle? = writeTo?.let { files.openAppendWriter(it, null) }
        writer.use {
            if (picked.totalBytes == 0L) {
                writer?.flushAndSync()
                return emptyList()
            }
            val reader = guarded(
                LogComponent.FILE,
                LogEvent.FILE_TASK_FAILED,
                "Failed to open import source",
            ) { files.openReader(picked.source) } ?: return null
            reader.use {
                val source = ReadFailureAsRefusal(reader)
                val hashes = mutableListOf<ByteArray>()
                val buffer = ByteArray(128 * 1024)
                var blockStart = 0L
                while (blockStart < picked.totalBytes) {
                    val blockEnd = minOf(blockStart + picked.blockSize, picked.totalBytes)
                    val hasher = crypto.sha256Hasher()
                    val complete = try {
                        FileIds.hashRange(source, blockStart, blockEnd, hasher, buffer) { chunk, length ->
                            writer?.write(chunk, 0, length)
                            picked.onBytes(length.toLong())
                        }
                    } catch (e: ImportReadException) {
                        // A mid-read I/O error: the import maps it to SourceUnreadable (typed refusal).
                        AppLog.error(
                            component = LogComponent.FILE,
                            event = LogEvent.FILE_TASK_FAILED,
                            message = "Failed to read import source",
                            throwable = e.cause,
                        )
                        return null
                    }
                    if (!complete) return null
                    hashes += hasher.digest()
                    blockStart = blockEnd
                }
                writer?.flushAndSync()
                return hashes
            }
        }
    }

    private class Picked(
        val source: FileSource,
        val fileName: String,
        val mimeType: String?,
        val totalBytes: Long,
        val blockSize: Int,
        val onBytes: (Long) -> Unit,
    ) {
        fun descriptor(
            fileId: FileId,
            hashes: List<ByteArray>,
            storage: FileStorage,
            source: FileSource,
            existing: FileDescriptor?,
            now: Instant,
        ) = FileDescriptor(
            fileId = fileId,
            fileName = fileName,
            mimeType = mimeType,
            totalBytes = totalBytes,
            blockSize = blockSize,
            blockHashes = hashes,
            storage = storage,
            source = source,
            status = FileDescriptorStatus.HELD,
            createdAt = existing?.createdAt ?: now,
        )
    }

    /** A read failure is a typed import refusal; write failures still propagate. */
    private class ReadFailureAsRefusal(
        private val delegate: PositionedHandle,
    ) : PositionedHandle by delegate {
        override suspend fun readFully(offset: Long, buf: ByteArray, length: Int): Int =
            try {
                delegate.readFully(offset, buf, length)
            } catch (e: IOException) {
                throw ImportReadException(e)
            }
    }

    private class ImportReadException(cause: IOException) : Exception(cause)

    private companion object {
        const val TMP_PREFIX = "tmp-"
    }
}
