package org.yapyap.orchestrator.file.receive

import kotlinx.io.files.Path
import org.yapyap.protocol.FileId

/**
 * Where a receive's in-progress bytes live. The final file and the store layout are the
 * [org.yapyap.orchestrator.file.FileStore]'s business.
 */
internal data class ReceivePaths(val incomingDir: Path) {
    fun part(fileId: FileId): Path = Path(incomingDir.toString(), "${fileId.value}$PART_SUFFIX")
}

/** Suffix of a receive's in-progress file in `incoming/`. */
internal const val PART_SUFFIX = ".part"
