package org.yapyap.wiring

import org.yapyap.config.DesktopOs

internal actual fun releasePlatform(): String? =
    releasePlatformOf(System.getProperty("os.name").orEmpty(), System.getProperty("os.arch").orEmpty())

/** The desktop packages the release workflow builds; any other system or processor has none. */
internal fun releasePlatformOf(osName: String, osArch: String): String? {
    val arch = when (osArch.lowercase()) {
        "amd64", "x86_64" -> "x64"
        "aarch64", "arm64" -> "arm64"
        else -> return null
    }
    return when (DesktopOs.of(osName)) {
        DesktopOs.LINUX -> if (arch == "x64") "linux-x64" else null
        DesktopOs.WINDOWS -> if (arch == "x64") "windows-x64" else null
        DesktopOs.MACOS -> "macos-$arch"
        DesktopOs.OTHER -> null
    }
}
