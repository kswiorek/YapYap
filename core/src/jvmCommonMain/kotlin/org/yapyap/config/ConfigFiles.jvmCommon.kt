package org.yapyap.config

import kotlinx.io.files.Path
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

// Not Path.of: Android has that only from version 14 on.
internal actual fun replaceConfigFile(file: Path, text: String) =
    replaceOwnerOnlyFile(Paths.get(file.toString()), text)

/**
 * Replaces [file] by one with [text] that only its owner can read: a temporary file beside it is written, synced and
 * renamed over it. On Windows the user's profile folder is what keeps other users out.
 */
internal fun replaceOwnerOnlyFile(file: java.nio.file.Path, text: String) {
    // Where the system's files have an owner's rights, this one is created with 0600.
    val temporary = Files.createTempFile(file.toAbsolutePath().parent, ".${file.fileName}", ".tmp")
    try {
        FileChannel.open(temporary, StandardOpenOption.WRITE).use { channel ->
            val bytes = ByteBuffer.wrap(text.encodeToByteArray())
            while (bytes.hasRemaining()) channel.write(bytes)
            channel.force(true)
        }
        Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        Files.deleteIfExists(temporary)
    }
}
