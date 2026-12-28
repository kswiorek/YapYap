package org.yapyap.wiring

import android.app.ActivityManager
import android.app.ActivityManager.RunningAppProcessInfo
import android.app.ApplicationExitInfo
import android.content.Context
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.logging.LogLevel
import org.yapyap.logging.guarded
import kotlin.time.Instant

/** The ends of this app's processes that Android recorded after [sinceMillis], oldest first; it keeps the last few. */
internal fun processEndsAfter(context: Context, sinceMillis: Long): List<ProcessEnd> = guarded(
    LogComponent.ORCHESTRATOR,
    LogEvent.PROCESS_ENDED,
    "Android's record of earlier runs can't be read",
    level = LogLevel.WARN,
) {
    context.getSystemService(ActivityManager::class.java)
        .getHistoricalProcessExitReasons(null, 0, 0)
        .filter { it.timestamp > sinceMillis }
        .sortedBy { it.timestamp }
        .map(::processEnd)
}.orEmpty()

private fun processEnd(info: ApplicationExitInfo) = ProcessEnd(
    at = Instant.fromEpochMilliseconds(info.timestamp),
    reason = reasonName(info.reason),
    details = buildMap {
        if (!info.description.isNullOrEmpty()) put("description", info.description)
        put("status", info.status)
        put("state", stateName(info.importance))
        // Zero: Android did not measure it.
        if (info.pss > 0) put("memoryMb", info.pss / 1024)
    },
    trace = if (info.reason == ApplicationExitInfo.REASON_ANR) mainThreadOf(info) else null,
)

/** What the main thread was stuck in, out of a freeze's trace of every thread. */
private fun mainThreadOf(info: ApplicationExitInfo): String? = guarded(
    LogComponent.ORCHESTRATOR,
    LogEvent.PROCESS_ENDED,
    "A freeze's trace can't be read",
    level = LogLevel.WARN,
) {
    info.traceInputStream?.bufferedReader()?.useLines(::mainThread)
}

/** The main thread's part of [trace], a thread dump whose threads are apart by an empty line; null without one. */
internal fun mainThread(trace: Sequence<String>): String? =
    trace.dropWhile { !it.startsWith("\"main\"") }.takeWhile { it.isNotBlank() }.joinToString("\n").ifEmpty { null }

/** A reason newer than the ones we know shows as its number. */
private fun reasonName(reason: Int): String = when (reason) {
    ApplicationExitInfo.REASON_ANR -> "it froze"
    ApplicationExitInfo.REASON_CRASH -> "it crashed"
    ApplicationExitInfo.REASON_CRASH_NATIVE -> "it crashed in native code"
    ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "a process it depended on died"
    ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "Android stopped it for using too much"
    ApplicationExitInfo.REASON_EXIT_SELF -> "it exited by itself"
    ApplicationExitInfo.REASON_FREEZER -> "Android could not keep it paused"
    ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "it could not start"
    ApplicationExitInfo.REASON_LOW_MEMORY -> "Android needed the memory"
    ApplicationExitInfo.REASON_OTHER -> "Android stopped it"
    ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE -> "the app was disabled or changed"
    ApplicationExitInfo.REASON_PACKAGE_UPDATED -> "the app was updated"
    ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "a permission changed"
    ApplicationExitInfo.REASON_SIGNALED -> "it was killed by a signal"
    ApplicationExitInfo.REASON_USER_REQUESTED -> "the user stopped it, or it was updated"
    ApplicationExitInfo.REASON_USER_STOPPED -> "its user was stopped"
    else -> "reason $reason"
}

/** How much the process mattered to Android when it ended. */
private fun stateName(importance: Int): String = when {
    importance <= RunningAppProcessInfo.IMPORTANCE_FOREGROUND -> "on screen"
    importance <= RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE -> "foreground service"
    importance < RunningAppProcessInfo.IMPORTANCE_CACHED -> "background"
    else -> "cached"
}
