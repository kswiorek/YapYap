package org.yapyap.gui.platform

import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readString
import kotlinx.io.writeString
import org.yapyap.gui.session.runGuarded

/** The UI preferences file `ui-prefs.json` under the data directory, on every platform. */
class PrefsFile(private val dir: Path) {
    private val path = Path(dir, "ui-prefs.json")

    /** The stored JSON, or null when there is none yet or it cannot be read. */
    fun read(): String? = runGuarded {
        if (SystemFileSystem.exists(path)) SystemFileSystem.source(path).buffered().use { it.readString() } else null
    }.getOrNull()

    /** Throws on I/O failure; the preferences controller owns the failure policy. */
    fun write(raw: String) {
        SystemFileSystem.createDirectories(dir)
        SystemFileSystem.sink(path).buffered().use { it.writeString(raw) }
    }
}
