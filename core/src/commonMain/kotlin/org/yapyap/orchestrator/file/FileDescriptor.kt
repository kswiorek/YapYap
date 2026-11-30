package org.yapyap.orchestrator.file

import org.yapyap.protocol.FileId
import kotlin.time.Instant

/**
 * Where the bytes live (design §10). Copies are removed with their bytes when the user deletes
 * them; references are never deleted, only unindexed.
 */
public enum class FileStorage {
    COPY,
    REFERENCE,
}

/** Holder-side liveness of a descriptor. A rotted reference stops being served. */
public enum class FileDescriptorStatus {
    HELD,
    SOURCE_LOST,

    /** The user deleted the file: a permanent marker, so it is never re-fetched by itself. */
    DELETED,
}

/**
 * Permanent store index entry (design §13 `file_descriptors`): what we hold.
 * Keys are per transfer and never stored here.
 */
internal data class FileDescriptor(
    val fileId: FileId,
    val fileName: String,
    val mimeType: String?,
    val totalBytes: Long,
    val blockSize: Int,
    val blockHashes: List<ByteArray>,
    val storage: FileStorage,
    /** Store path for COPY; the original path or content URI for REFERENCE. */
    val source: FileSource,
    val status: FileDescriptorStatus,
    val createdAt: Instant,
)
