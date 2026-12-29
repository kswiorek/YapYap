package org.yapyap.config

/** The desktop system this runs on. */
internal enum class DesktopOs {
    LINUX,
    MACOS,
    WINDOWS,

    /** One without packages of ours. */
    OTHER;

    companion object {
        val current: DesktopOs = of(System.getProperty("os.name").orEmpty())

        /** The system Java calls [name] (its `os.name`). */
        fun of(name: String): DesktopOs = when {
            name.startsWith("Linux", ignoreCase = true) -> LINUX
            name.startsWith("Mac", ignoreCase = true) || name.startsWith("Darwin", ignoreCase = true) -> MACOS
            name.startsWith("Windows", ignoreCase = true) -> WINDOWS
            else -> OTHER
        }
    }
}
