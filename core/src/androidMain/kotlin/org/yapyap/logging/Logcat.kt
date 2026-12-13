package org.yapyap.logging

import android.util.Log

/** Writes [line] to logcat at [level], under the tag `YapYap`; the console of Android's [FileAppLogger]. */
internal fun logcat(level: LogLevel, line: String) {
    val priority = when (level) {
        LogLevel.DEBUG -> Log.DEBUG
        LogLevel.INFO -> Log.INFO
        LogLevel.WARN -> Log.WARN
        LogLevel.ERROR -> Log.ERROR
    }
    Log.println(priority, "YapYap", line)
}
