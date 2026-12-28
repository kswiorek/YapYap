package org.yapyap.gui.platform

import com.sun.jna.Native
import com.sun.jna.win32.StdCallLibrary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.yapyap.gui.platform.input.FreedesktopScreenSaver
import org.yapyap.gui.platform.input.SCREEN_SAVER_BUS
import org.yapyap.gui.platform.input.SCREEN_SAVER_OBJECT
import org.yapyap.gui.session.runGuarded
import kotlin.time.Duration.Companion.seconds

/** How often Windows is told that the screen is in use; its shortest wait before the screen goes off is a minute. */
private val WINDOWS_REMINDER = 30.seconds

/**
 * Keeps the screen on and unlocked until cancelled. A system that offers no way to, or refuses, turns it off as usual.
 */
internal suspend fun keepScreenAwake() = withContext(Dispatchers.IO) {
    runGuarded {
        when (DesktopOs.current) {
            DesktopOs.Linux -> inhibitScreenSaver()
            DesktopOs.MacOs -> caffeinate()
            DesktopOs.Windows -> remindWindows()
            DesktopOs.Other -> Unit
        }
    }
}

/** KDE's and GNOME's; both forget it by themselves when the app ends. */
private suspend fun inhibitScreenSaver() {
    val bus = sessionBus ?: return
    if (!bus.hasService(SCREEN_SAVER_BUS)) return
    val screenSaver = bus.getRemoteObject(SCREEN_SAVER_BUS, SCREEN_SAVER_OBJECT, FreedesktopScreenSaver::class.java)
    val cookie = screenSaver.inhibit("YapYap", "Watching a stream")
    try {
        awaitCancellation()
    } finally {
        screenSaver.unInhibit(cookie)
    }
}

/** macOS's own tool; it ends with the app (`-w`) if it is not stopped before. */
private suspend fun caffeinate() {
    val process = ProcessBuilder("caffeinate", "-d", "-w", ProcessHandle.current().pid().toString()).start()
    try {
        awaitCancellation()
    } finally {
        process.destroy()
    }
}

/** Each call starts the wait for the screen anew. The lasting form belongs to one thread, which a coroutine has none of. */
private suspend fun remindWindows() {
    val kernel32 = Native.load("kernel32", AwakeKernel32::class.java)
    while (true) {
        kernel32.SetThreadExecutionState(ES_SYSTEM_REQUIRED or ES_DISPLAY_REQUIRED)
        delay(WINDOWS_REMINDER)
    }
}

private const val ES_SYSTEM_REQUIRED = 1
private const val ES_DISPLAY_REQUIRED = 2

@Suppress("FunctionName")
interface AwakeKernel32 : StdCallLibrary {
    fun SetThreadExecutionState(flags: Int): Int
}
