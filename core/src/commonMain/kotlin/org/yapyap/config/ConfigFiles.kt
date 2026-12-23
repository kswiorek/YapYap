package org.yapyap.config

import kotlinx.io.Buffer
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readString
import kotlinx.io.writeString
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent

// How the text files of the data directory that a user may edit are read and written.

/**
 * The text of [file], or null when there is none.
 *
 * @throws kotlinx.io.IOException when it is there and can't be read.
 */
internal fun readConfigFile(file: Path): String? {
    if (!SystemFileSystem.exists(file)) return null
    val buffer = Buffer()
    SystemFileSystem.source(file).use { source ->
        while (source.readAtMostTo(buffer, Long.MAX_VALUE) != -1L) {
            // read until exhausted
        }
    }
    return buffer.readString()
}

/**
 * Replaces [file] whole: a power cut in the middle leaves the old file, not an empty one. What is written may be a
 * secret, so only the user who runs YapYap can read it.
 */
internal fun replaceConfigFile(file: Path, text: String) {
    val temporary = Path("$file.tmp")
    SystemFileSystem.sink(temporary).close()
    restrictToOwner(temporary)
    val buffer = Buffer()
    buffer.writeString(text)
    SystemFileSystem.sink(temporary).use { sink ->
        sink.write(buffer, buffer.size)
        sink.flush()
    }
    SystemFileSystem.atomicMove(temporary, file)
}

/** Takes other users' access to [file] away, where the system's files have such rights. */
internal expect fun restrictToOwner(file: Path)

internal fun logConfigReadError(file: Path, error: Exception) {
    AppLog.error(
        component = LogComponent.CONFIG,
        event = LogEvent.CONFIG_READ_FAILED,
        message = "Failed to read config file:",
        throwable = error,
        fields = mapOf("file" to file),
    )
}
