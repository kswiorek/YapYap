package org.yapyap.orchestrator.file

import kotlinx.io.files.Path

/**
 * Where a file's bytes live (design §10): a platform path, or an Android content URI whose
 * persisted permission the GUI holds.
 */
public sealed interface FileSource {
    /** A platform file path. */
    public data class LocalPath(val path: Path) : FileSource

    /** An Android content URI (persistable permission held by the GUI). */
    public data class ContentUri(val uri: String) : FileSource
}
