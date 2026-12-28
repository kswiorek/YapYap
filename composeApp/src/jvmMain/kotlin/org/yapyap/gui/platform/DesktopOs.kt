package org.yapyap.gui.platform

/** The desktop system this runs on. */
enum class DesktopOs {
    Linux,
    MacOs,
    Windows,

    /** One the app has no packages for. */
    Other;

    companion object {
        val current: DesktopOs = of(System.getProperty("os.name").orEmpty())

        /** The system Java calls [name] (its `os.name`). */
        internal fun of(name: String): DesktopOs = when {
            name.startsWith("Linux", ignoreCase = true) -> Linux
            name.startsWith("Mac", ignoreCase = true) || name.startsWith("Darwin", ignoreCase = true) -> MacOs
            name.startsWith("Windows", ignoreCase = true) -> Windows
            else -> Other
        }
    }
}
