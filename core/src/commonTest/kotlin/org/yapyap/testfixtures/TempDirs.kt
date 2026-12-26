package org.yapyap.testfixtures

import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.files.SystemTemporaryDirectory
import kotlin.uuid.Uuid

/**
 * The temporary directories one test class makes, removed together: [create] each under the system temp directory and
 * call [deleteAll] from an `@AfterTest`, so no run leaves anything there.
 */
internal class TempDirs {
    private val made = mutableListOf<Path>()

    /** A new empty directory whose name starts with [prefix]. */
    fun create(prefix: String): Path = Path(SystemTemporaryDirectory, "$prefix-${Uuid.random()}").also {
        SystemFileSystem.createDirectories(it, mustCreate = true)
        made += it
    }

    /** Deletes every directory [create] made, with its contents. */
    fun deleteAll() {
        made.forEach(::deleteRecursively)
        made.clear()
    }

    private fun deleteRecursively(path: Path) {
        if (SystemFileSystem.metadataOrNull(path)?.isDirectory == true) {
            SystemFileSystem.list(path).forEach(::deleteRecursively)
        }
        SystemFileSystem.delete(path, mustExist = false)
    }
}
