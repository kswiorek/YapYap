package org.yapyap.transport.tor.backend

import com.sun.jna.Function
import com.sun.jna.NativeLibrary
import com.sun.jna.WString
import io.matthewnelson.kmp.file.File
import io.matthewnelson.kmp.tor.common.api.ResourceLoader
import io.matthewnelson.kmp.tor.resource.exec.tor.ResourceLoaderTorExec
import org.yapyap.config.DesktopOs

internal actual fun createResourceLoader(resourceDir: File): ResourceLoader.Tor {
    return ResourceLoaderTorExec.getOrCreate(resourceDir)
}

/**
 * On Windows Tor takes its paths in the system's code page, and does not start in a folder whose name has letters that
 * page lacks. Such a folder goes by its short name, unless its disk has none.
 */
internal actual fun torDirectory(directory: File): File {
    if (DesktopOs.current != DesktopOs.WINDOWS || directory.path.all { it.code < 128 }) return directory
    val getShortPathName = NativeLibrary.getInstance("kernel32").getFunction("GetShortPathNameW", Function.ALT_CONVENTION)
    val short = CharArray(WINDOWS_MAX_PATH)
    val length = getShortPathName.invokeInt(arrayOf(WString(directory.absolutePath), short, short.size))
    return if (length in 1..<short.size) File(String(short, 0, length)) else directory
}

private const val WINDOWS_MAX_PATH = 260
