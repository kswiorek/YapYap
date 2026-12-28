package org.yapyap.logging

import kotlinx.io.files.Path

internal object AppLog {
    private var delegate: AppLogger = NoopAppLogger

    /** Installs [logger], closing the one it replaces. */
    fun init(logger: AppLogger) {
        val previous = delegate
        delegate = logger
        previous.close()
    }

    /** Closes the installed logger; lines go nowhere until the next [init]. */
    fun reset() {
        init(NoopAppLogger)
    }

    /** The installed logger's [AppLogger.copy]. */
    fun copy(): Path? = delegate.copy()

    fun debug(
        component: LogComponent,
        event: LogEvent,
        message: String,
        fields: Map<String, Any?> = emptyMap(),
    ) = delegate.debug(component, event, message, fields)

    fun info(
        component: LogComponent,
        event: LogEvent,
        message: String,
        fields: Map<String, Any?> = emptyMap(),
    ) = delegate.info(component, event, message, fields)

    fun warn(
        component: LogComponent,
        event: LogEvent,
        message: String,
        fields: Map<String, Any?> = emptyMap(),
    ) = delegate.warn(component, event, message, fields)

    fun error(
        component: LogComponent,
        event: LogEvent,
        message: String,
        throwable: Throwable? = null,
        fields: Map<String, Any?> = emptyMap(),
    ) = delegate.error(component, event, message, throwable, fields)
}