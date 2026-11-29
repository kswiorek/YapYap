package org.yapyap.logging

import kotlin.coroutines.cancellation.CancellationException

/**
 * The core's one catch-and-log shape: runs [block] as work whose failure must not take its caller
 * down — a guarded launch, a best-effort send, a fail-closed lookup. Cancellation propagates; any
 * other exception is logged as [event] at [level] with [message] and the result is null, which the
 * caller maps to its own fallback.
 */
//TODO: replace the remaining hand-rolled catch-and-log blocks across the core with guarded
internal inline fun <T> guarded(
    component: LogComponent,
    event: LogEvent,
    message: String,
    fields: Map<String, Any?> = emptyMap(),
    level: LogLevel = LogLevel.ERROR,
    block: () -> T,
): T? =
    try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logFailure(component, event, message, fields, level, e)
        null
    }

private fun logFailure(
    component: LogComponent,
    event: LogEvent,
    message: String,
    fields: Map<String, Any?>,
    level: LogLevel,
    error: Exception,
) {
    when (level) {
        LogLevel.DEBUG -> AppLog.debug(component, event, message, fields + ("error" to error.toString()))
        LogLevel.INFO -> AppLog.info(component, event, message, fields + ("error" to error.toString()))
        LogLevel.WARN -> AppLog.warn(component, event, message, fields + ("error" to error.toString()))
        LogLevel.ERROR -> AppLog.error(component, event, message, error, fields)
    }
}
