package org.yapyap.logging

internal actual fun logUncaughtExceptions() {
    val current = Thread.getDefaultUncaughtExceptionHandler()
    if (current !is LoggingHandler) Thread.setDefaultUncaughtExceptionHandler(LoggingHandler(current))
}

/** Logs, then hands on to [next]: Android's ends the app. Without one, prints as the JVM itself would. */
private class LoggingHandler(private val next: Thread.UncaughtExceptionHandler?) : Thread.UncaughtExceptionHandler {
    override fun uncaughtException(thread: Thread, error: Throwable) {
        logUncaught(error, where = thread.name)
        if (next != null) next.uncaughtException(thread, error) else error.printStackTrace()
    }
}
