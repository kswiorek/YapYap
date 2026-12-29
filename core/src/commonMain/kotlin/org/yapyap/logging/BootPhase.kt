package org.yapyap.logging

/** Says that the start-up [reached] a phase; start-up times are read from these lines (docs/modules/startup.md). */
internal fun logBootPhase(component: LogComponent, reached: String) {
    AppLog.info(component = component, event = LogEvent.BOOT_PHASE, message = reached)
}
