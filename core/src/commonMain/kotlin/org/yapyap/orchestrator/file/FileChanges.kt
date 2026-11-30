package org.yapyap.orchestrator.file

import kotlinx.coroutines.flow.Flow
import org.yapyap.protocol.FileId

/**
 * The ids of files whose rows a store just wrote. Implemented by the stores of the tables a
 * file's GUI state is read from (`file_descriptors`, `file_receives`, `pending_file_pulls`), so
 * every write is announced where it happens. Writers never wait on a collector: the feed buffers
 * without bound, and with no collector nothing is kept.
 */
internal interface FileChanges {
    val changes: Flow<FileId>
}
