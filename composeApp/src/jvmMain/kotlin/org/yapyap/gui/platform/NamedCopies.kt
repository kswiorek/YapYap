package org.yapyap.gui.platform

import org.yapyap.gui.session.runGuarded
import java.io.File
import java.nio.file.Files

/** What Windows allows in no file name; a `/` separates directories everywhere. */
private val FORBIDDEN = Regex("""[<>:"/\\|?*\u0000-\u001F]""")

/** Names of devices, which no file on Windows can have, whatever its extension. */
private val DEVICES = Regex("""(con|prn|aux|nul|com\d|lpt\d)(\..*)?""", RegexOption.IGNORE_CASE)

/** Marks a file as coming from the internet: Windows then warns before it runs a program, and Office opens it protected. */
private const val FROM_THE_INTERNET = "[ZoneTransfer]\r\nZoneId=3\r\n"

/** [name], which may come from any system, as a file on Windows can have it: `_` for what it can't contain. */
internal fun windowsFileName(name: String): String {
    val allowed = name.replace(FORBIDDEN, "_").trimEnd('.', ' ')
    return if (allowed.isEmpty() || DEVICES.matches(allowed)) "_$allowed" else allowed
}

/**
 * A copy of [stored] called [name], in a directory of its own for as long as the app runs. A stored file is called by its
 * id, while Windows and macOS choose the program for a file by its extension.
 */
internal fun namedCopy(stored: File, name: String): File {
    val directory = Files.createTempDirectory("yapyap-opened").toFile()
    // In this order: what was registered last is deleted first.
    directory.deleteOnExit()
    val copy = File(directory, windowsFileName(name))
    copy.deleteOnExit()
    stored.copyTo(copy)
    // An alternate stream of the file, which only NTFS has.
    if (DesktopOs.current == DesktopOs.Windows) {
        runGuarded { File("$copy:Zone.Identifier").writeText(FROM_THE_INTERNET) }
    }
    return copy
}
