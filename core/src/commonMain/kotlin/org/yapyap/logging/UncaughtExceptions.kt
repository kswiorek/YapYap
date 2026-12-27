package org.yapyap.logging

/**
 * Has every exception nobody caught logged, before the platform does with it what it did so far (on a phone it ends the
 * app). Applies to the whole process; calling it again changes nothing.
 */
internal expect fun logUncaughtExceptions()

/** Logs [error] as uncaught in [where]; a logger that fails must not hide the crash itself. */
internal fun logUncaught(error: Throwable, where: String) {
    runCatching {
        AppLog.error(
            component = LogComponent.ORCHESTRATOR,
            event = LogEvent.UNCAUGHT_EXCEPTION,
            message = "Uncaught exception",
            throwable = error,
            fields = mapOf("where" to where),
        )
    }
}
