@file:OptIn(ExperimentalForeignApi::class)

package org.yapyap.testfixtures

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import kotlin.uuid.Uuid

/** The temporary directories one test class makes, as the JVM tests' `TempDirs`. */
internal class TempDirs {
    private val made = mutableListOf<Path>()

    /** A new empty directory whose name starts with [prefix]. */
    fun create(prefix: String): Path = Path(NSTemporaryDirectory(), "$prefix-${Uuid.random()}").also {
        SystemFileSystem.createDirectories(it)
        made += it
    }

    /** Deletes every directory [create] made, with its contents. */
    fun deleteAll() {
        made.forEach { NSFileManager.defaultManager.removeItemAtPath(it.toString(), error = null) }
        made.clear()
    }
}
