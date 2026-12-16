package org.yapyap.orchestrator.file

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import org.yapyap.persistence.File_descriptors
import org.yapyap.persistence.YapYapDatabase
import org.yapyap.persistence.databaseDispatcher
import org.yapyap.protocol.FileId

internal fun encodeBlockHashes(hashes: List<ByteArray>): ByteArray {
    hashes.forEach { require(it.size == 32) { "block hash must be 32 bytes" } }
    val out = ByteArray(hashes.size * 32)
    hashes.forEachIndexed { i, h -> h.copyInto(out, i * 32) }
    return out
}

internal fun decodeBlockHashes(blob: ByteArray): List<ByteArray> {
    require(blob.size % 32 == 0) { "block_hashes blob must be a multiple of 32 but was ${blob.size}" }
    return List(blob.size / 32) { i -> blob.copyOfRange(i * 32, (i + 1) * 32) }
}

private const val PATH_KIND_PATH = "PATH"
private const val PATH_KIND_CONTENT_URI = "CONTENT_URI"

private fun FileSource.storedPath(): String = when (this) {
    is FileSource.LocalPath -> path.toString()
    is FileSource.ContentUri -> uri
}

private fun FileSource.storedKind(): String = when (this) {
    is FileSource.LocalPath -> PATH_KIND_PATH
    is FileSource.ContentUri -> PATH_KIND_CONTENT_URI
}

/** An unknown `path_kind` is a corrupt row: fail fast rather than guess where the bytes live. */
private fun fileSource(path: String, kind: String): FileSource = when (kind) {
    PATH_KIND_PATH -> FileSource.LocalPath(Path(path))
    PATH_KIND_CONTENT_URI -> FileSource.ContentUri(path)
    else -> error("unknown path_kind '$kind'")
}

/** Read-only view of `file_descriptors`, for everyone but its writer, the [FileStore]. */
internal interface FileDescriptorReader {
    suspend fun findById(fileId: FileId): FileDescriptor?

    /** Every DELETED descriptor: the receive engine repairs their leftover rows and bytes. */
    suspend fun deleted(): List<FileDescriptor>

    /**
     * Descriptors nothing references: no message attachment and no profile media ref (see [isReferenced]).
     * A crash between import and append leaves these (startup pass); superseded profile media is collected here too.
     */
    suspend fun unreferenced(): List<FileDescriptor>

    /**
     * A file is referenced iff a `message_attachments` row or a `media_refs` row names it. Only unreferenced
     * descriptors are deleted by the startup pass; a file is never deleted while anything names it.
     */
    suspend fun isReferenced(fileId: FileId): Boolean

    /** Every descriptor but the DELETED markers (HELD and SOURCE_LOST), newest first. */
    suspend fun stored(): List<FileDescriptor>
}

/**
 * Owner of `file_descriptors` (guide §4). Generated `fileQueries` stay here. Only the [FileStore]
 * holds this interface; everyone else reads through [FileDescriptorReader].
 */
internal interface FileDescriptorStore : FileDescriptorReader {
    suspend fun upsert(descriptor: FileDescriptor)
    suspend fun deleteById(fileId: FileId)
    suspend fun setStatus(fileId: FileId, status: FileDescriptorStatus)
    suspend fun markSourceLost(fileId: FileId)
    suspend fun markHeld(descriptor: FileDescriptor)
}

internal class DefaultFileDescriptorStore(
    database: YapYapDatabase,
    private val dbDispatcher: CoroutineDispatcher = databaseDispatcher,
) : FileDescriptorStore, FileChanges {
    private val queries = database.fileQueries
    private val feed = MutableSharedFlow<FileId>(extraBufferCapacity = Int.MAX_VALUE)
    override val changes: Flow<FileId> = feed.asSharedFlow()

    override suspend fun upsert(descriptor: FileDescriptor): Unit = withContext(dbDispatcher) {
        queries.insertFileDescriptor(
            file_id = descriptor.fileId,
            file_name = descriptor.fileName,
            mime_type = descriptor.mimeType,
            total_bytes = descriptor.totalBytes,
            block_size = descriptor.blockSize.toLong(),
            block_hashes = encodeBlockHashes(descriptor.blockHashes),
            storage = descriptor.storage,
            path = descriptor.source.storedPath(),
            path_kind = descriptor.source.storedKind(),
            status = descriptor.status,
            created_at = descriptor.createdAt,
        )
        feed.tryEmit(descriptor.fileId)
    }

    override suspend fun findById(fileId: FileId): FileDescriptor? = withContext(dbDispatcher) {
        queries.selectFileDescriptorById(fileId).executeAsOneOrNull()?.toDescriptor()
    }

    override suspend fun deleteById(fileId: FileId): Unit = withContext(dbDispatcher) {
        queries.deleteFileDescriptorById(fileId)
        feed.tryEmit(fileId)
    }

    override suspend fun setStatus(fileId: FileId, status: FileDescriptorStatus): Unit = withContext(dbDispatcher) {
        queries.updateFileDescriptorStatus(status, fileId)
        feed.tryEmit(fileId)
    }

    override suspend fun deleted(): List<FileDescriptor> = withContext(dbDispatcher) {
        queries.selectDeletedFileDescriptors(FileDescriptorStatus.DELETED).executeAsList().map { it.toDescriptor() }
    }

    override suspend fun markSourceLost(fileId: FileId): Unit = withContext(dbDispatcher) {
        queries.markFileDescriptorSourceLost(fileId)
        feed.tryEmit(fileId)
    }

    override suspend fun unreferenced(): List<FileDescriptor> = withContext(dbDispatcher) {
        queries.selectUnreferencedFileDescriptors().executeAsList().map { it.toDescriptor() }
    }

    override suspend fun isReferenced(fileId: FileId): Boolean = withContext(dbDispatcher) {
        queries.selectFileIsReferenced(fileId).executeAsOne()
    }

    override suspend fun stored(): List<FileDescriptor> = withContext(dbDispatcher) {
        queries.selectStoredFileDescriptors(FileDescriptorStatus.DELETED).executeAsList().map { it.toDescriptor() }
    }

    override suspend fun markHeld(descriptor: FileDescriptor): Unit = withContext(dbDispatcher) {
        queries.updateFileDescriptorHeld(
            file_name = descriptor.fileName,
            mime_type = descriptor.mimeType,
            total_bytes = descriptor.totalBytes,
            block_size = descriptor.blockSize.toLong(),
            block_hashes = encodeBlockHashes(descriptor.blockHashes),
            storage = descriptor.storage,
            path = descriptor.source.storedPath(),
            path_kind = descriptor.source.storedKind(),
            file_id = descriptor.fileId,
        )
        feed.tryEmit(descriptor.fileId)
    }

    private fun File_descriptors.toDescriptor(): FileDescriptor = FileDescriptor(
        fileId = file_id,
        fileName = file_name,
        mimeType = mime_type,
        totalBytes = total_bytes,
        blockSize = block_size.toInt(),
        blockHashes = decodeBlockHashes(block_hashes),
        storage = storage,
        source = fileSource(path, path_kind),
        status = status,
        createdAt = created_at,
    )
}
