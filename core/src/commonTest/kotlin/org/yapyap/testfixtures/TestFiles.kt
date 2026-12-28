package org.yapyap.testfixtures

import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray

/** Plain file reads and writes for tests that prepare or inspect files, the same on every platform. */
internal object TestFiles {
    fun write(path: Path, bytes: ByteArray) = SystemFileSystem.sink(path).buffered().use { it.write(bytes) }

    fun writeText(path: Path, text: String) = write(path, text.encodeToByteArray())

    fun read(path: Path): ByteArray = SystemFileSystem.source(path).buffered().use { it.readByteArray() }

    fun readText(path: Path): String = read(path).decodeToString()

    /** The names in [directory], sorted; empty when it does not exist. */
    fun names(directory: Path): List<String> =
        if (SystemFileSystem.exists(directory)) SystemFileSystem.list(directory).map { it.name }.sorted() else emptyList()

    /** Overwrites the bytes at [offset] in place, as a file changed or damaged behind the app's back. */
    fun overwrite(path: Path, offset: Long, vararg bytes: Int) {
        val content = read(path)
        bytes.forEachIndexed { i, value -> content[offset.toInt() + i] = value.toByte() }
        write(path, content)
    }
}
