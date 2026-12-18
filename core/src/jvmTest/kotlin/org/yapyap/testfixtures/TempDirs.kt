package org.yapyap.testfixtures

import kotlinx.io.files.Path
import java.io.File
import java.nio.file.Files

/**
 * The temporary directories one test class makes, removed together: [create] each under the system temp directory and
 * call [deleteAll] from an `@AfterTest`, so no run leaves anything in `/tmp`.
 */
internal class TempDirs {
    private val made = mutableListOf<File>()

    /** A new empty directory whose name starts with [prefix]. */
    fun create(prefix: String): Path {
        val dir = Files.createTempDirectory("$prefix-").toFile()
        made += dir
        return Path(dir.absolutePath)
    }

    /** Deletes every directory [create] made, with its contents. */
    fun deleteAll() {
        made.forEach { it.deleteRecursively() }
        made.clear()
    }
}
