package org.yapyap.gui.platform

import java.io.IOException

/** The launcher hands its second stage work through this variable; a child that inherits it starts bare `java`. */
internal const val LAUNCHER_STAGE_VARIABLE = "_JPACKAGE_LAUNCHER"

/** The launcher points this at the app's own libraries, which another program must not load. */
private const val LIBRARY_PATH_VARIABLE = "LD_LIBRARY_PATH"

/**
 * Opens [target], a URL or an absolute path, in the user's program for it on a Linux desktop: null on other systems
 * and where `xdg-open` is missing, so the caller falls back to AWT. AWT itself opens things through GTK, which the
 * desktop need not have, and then supports nothing.
 */
internal fun xdgOpen(target: String, opener: String = "xdg-open"): Process? {
    if (!System.getProperty("os.name").orEmpty().startsWith("Linux")) return null
    return try {
        ProcessBuilder(opener, target)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .apply { environment().keys.removeAll(setOf(LAUNCHER_STAGE_VARIABLE, LIBRARY_PATH_VARIABLE)) }
            .start()
    } catch (_: IOException) {
        null
    }
}
