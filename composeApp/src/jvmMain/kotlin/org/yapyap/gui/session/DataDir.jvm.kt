package org.yapyap.gui.session

import kotlinx.io.files.Path
import java.io.File

actual fun resolveDataDirectory(): Path = defaultDataDirectory()

actual fun isWritableDirectory(path: Path): Boolean =
    runCatching { File(path.toString()).canWrite() }.getOrDefault(false)

actual fun dataDirOverride(): String? =
    System.getProperty("yapyap.dataDir") ?: System.getenv("YAPYAP_DATA")

actual fun packagedDataDirectory(): String? = resolvePackagedDataDirectory(
    // jpackage's launcher sets jpackage.app-version in its .cfg for packaged apps; `gradlew run` never does.
    packaged = !System.getProperty("jpackage.app-version").isNullOrBlank(),
    home = System.getProperty("user.home"),
    macOs = isMacOs(),
    appDir = System.getProperty("compose.application.compose.dir"),
)

internal fun resolvePackagedDataDirectory(
    packaged: Boolean,
    home: String?,
    macOs: Boolean,
    appDir: String? = null,
): String? = when {
    !packaged -> null
    // A macOS app bundle is code-signed and must not be written to, unlike the portable Linux/Windows image.
    macOs -> home?.let { Path(it, "Library", "Application Support", "YapYap").toString() }
    appDir != null -> Path(appDir, "data").toString()
    else -> null
}

private fun isMacOs(): Boolean {
    val os = System.getProperty("os.name").orEmpty().lowercase()
    return "mac" in os || "darwin" in os
}

actual fun userHome(): String? = System.getProperty("user.home")
