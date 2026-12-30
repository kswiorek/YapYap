@file:OptIn(ExperimentalForeignApi::class)

package org.yapyap.gui.platform

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.io.IOException
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import org.yapyap.gui.session.runGuarded
import platform.Foundation.NSData
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.writeToFile
import kotlin.uuid.Uuid

/**
 * The files on their way in or out of the app, each in a directory of its own under its own name: copies the system
 * handed over, and stored files (whose names are ids) named for the screen that shows or saves them. They live in the
 * temporary directory until they are used, and what is left goes at the next launch.
 */
internal object PickedFiles {
    private val directory = Path(NSTemporaryDirectory(), "yapyap-files")

    /** Moves [files], which the system may delete at any time, here; one that cannot be moved is left out. */
    fun take(files: List<Path>): List<Path> = files.mapNotNull { file -> runGuarded { take(file) }.getOrNull() }

    fun take(file: Path): Path = place(file.name).also { SystemFileSystem.atomicMove(file, it) }

    /** [content] in a new file called [name]. */
    fun write(name: String, content: NSData): Path {
        val target = place(name)
        if (!content.writeToFile(target.toString(), atomically = false)) throw IOException("Cannot write the file")
        return target
    }

    /** [stored] under [name], without copying its content where the file system can. */
    fun named(stored: Path, name: String): Path {
        val target = place(name.substringAfterLast('/').ifBlank { "file" })
        val files = NSFileManager.defaultManager
        val placed = files.linkItemAtPath(stored.toString(), target.toString(), error = null) ||
                files.copyItemAtPath(stored.toString(), target.toString(), error = null)
        if (!placed) throw IOException("Cannot read the file")
        return target
    }

    /** Deletes files [take], [write] or [named] returned, with their directories. */
    fun delete(files: List<Path>) = files.forEach { file -> file.parent?.let(::deleteAll) }

    fun deleteLeftovers() = deleteAll(directory)

    private fun place(name: String): Path {
        val own = Path(directory, Uuid.random().toString())
        SystemFileSystem.createDirectories(own)
        return Path(own, name)
    }

    private fun deleteAll(path: Path) {
        NSFileManager.defaultManager.removeItemAtPath(path.toString(), error = null)
    }
}
