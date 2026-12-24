package org.yapyap.config

import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.writeString

/** An app's files are its own on iOS, so nobody has to be kept out. */
internal actual fun replaceConfigFile(file: Path, text: String) {
    val temporary = Path("$file.tmp")
    SystemFileSystem.sink(temporary).buffered().use { it.writeString(text) }
    SystemFileSystem.atomicMove(temporary, file)
}
