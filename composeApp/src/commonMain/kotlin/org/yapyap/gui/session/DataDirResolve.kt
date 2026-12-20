package org.yapyap.gui.session

import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem

/**
 * Data-directory resolution order (plan §1):
 * 1) `YAPYAP_DATA` env / `-Dyapyap.dataDir` (multi-instance dev)
 * 2) packaged app → the platform's packaged data directory: `~/Library/Application Support/YapYap` on macOS
 *    (writing inside the `.app` bundle would break its code signature); elsewhere
 *    `<compose.application.compose.dir>/data` when the runtime supplies that property
 * 3) fallback → `~/.yapyap` (dev runs included), or `./.yapyap` if the home directory is unavailable
 * Android/iOS have their own actuals (app-private dirs).
 */
fun defaultDataDirectory(): Path {
    dataDirOverride()?.takeIf { it.isNotBlank() }?.let { return Path(it) }
    packagedDataDirectory()?.let { return Path(it) }
    val home = userHome()?.let { Path(it, ".yapyap") }
    if (home != null) {
        val probeOk = runCatching {
            if (!SystemFileSystem.exists(home)) {
                SystemFileSystem.createDirectories(home)
            }
            isWritableDirectory(home)
        }.getOrDefault(false)
        if (probeOk) return home
    }
    return Path(".yapyap")
}

expect fun packagedDataDirectory(): String?

expect fun userHome(): String?
