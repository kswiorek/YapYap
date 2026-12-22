package org.yapyap.wiring

internal actual fun releasePlatform(): String? =
    releasePlatformOf(System.getProperty("os.name").orEmpty(), System.getProperty("os.arch").orEmpty())

/** The desktop packages the release workflow builds; any other system or processor has none. */
internal fun releasePlatformOf(osName: String, osArch: String): String? {
    val os = osName.lowercase()
    val arch = when (osArch.lowercase()) {
        "amd64", "x86_64" -> "x64"
        "aarch64", "arm64" -> "arm64"
        else -> return null
    }
    return when {
        "linux" in os && arch == "x64" -> "linux-x64"
        "windows" in os && arch == "x64" -> "windows-x64"
        "mac" in os -> "macos-$arch"
        else -> null
    }
}
