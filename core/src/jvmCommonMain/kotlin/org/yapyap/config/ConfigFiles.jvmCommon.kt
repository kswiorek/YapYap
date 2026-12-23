package org.yapyap.config

import kotlinx.io.files.Path
import java.io.File

/** Has no effect on Windows, where the user's profile folder is closed to other users already. */
internal actual fun restrictToOwner(file: Path) {
    val target = File(file.toString())
    target.setReadable(false, false)
    target.setWritable(false, false)
    target.setReadable(true, true)
    target.setWritable(true, true)
}
