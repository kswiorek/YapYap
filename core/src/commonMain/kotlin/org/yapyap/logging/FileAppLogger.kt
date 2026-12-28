@file:OptIn(InternalCoroutinesApi::class)

package org.yapyap.logging

import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.internal.SynchronizedObject
import kotlinx.coroutines.internal.synchronized
import kotlinx.io.IOException
import kotlinx.io.Sink
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * How a [FileAppLogger] writes: lines below [minLevel] are dropped; [toFile] and [toConsole] pick the outputs (a relay
 * under systemd writes to the console only, journald keeps it); the file rotates at [maxFileBytes], keeping
 * [fileCount] files (`yapyap.log`, `yapyap.log.1`, …), the oldest deleted. Together they are what a user saves and sends
 * ([AppLogger.copy]), so they stay small enough for that. Local mechanics, chosen by the platform.
 */
internal data class LogConfig(
    val minLevel: LogLevel = LogLevel.INFO,
    val toFile: Boolean = true,
    val toConsole: Boolean = true,
    val maxFileBytes: Long = 3L * 1024 * 1024,
    val fileCount: Int = 3,
) {
    init {
        require(toFile || toConsole) { "A logger needs an output" }
        require(maxFileBytes > 0) { "maxFileBytes must be positive" }
        require(fileCount >= 1) { "fileCount must be at least 1" }
    }
}

/**
 * Writes each line, timestamped in UTC, to `yapyap.log` in [logDirectory] and to the platform's [console]
 * (standard output on the desktop, logcat on Android, the system log on iOS), as [config] says. The file stays open between lines; each line
 * is flushed to the OS at once (no fsync: the page cache batches the disk writes) so nothing is lost on a crash.
 * [close] releases the file; [AppLog] closes the logger it replaces.
 */
internal class FileAppLogger(
    private val logDirectory: Path,
    private val config: LogConfig = LogConfig(),
    private val console: (LogLevel, String) -> Unit,
) : AppLogger {

    private val logFile = Path(logDirectory, FILE_NAME)
    private val writeLock = SynchronizedObject()
    private var out: Sink? = null
    private var fileBytes = 0L

    override fun debug(component: LogComponent, event: LogEvent, message: String, fields: Map<String, Any?>) {
        log(LogLevel.DEBUG, component, event, message, null, fields)
    }

    override fun info(component: LogComponent, event: LogEvent, message: String, fields: Map<String, Any?>) {
        log(LogLevel.INFO, component, event, message, null, fields)
    }

    override fun warn(component: LogComponent, event: LogEvent, message: String, fields: Map<String, Any?>) {
        log(LogLevel.WARN, component, event, message, null, fields)
    }

    override fun error(
        component: LogComponent,
        event: LogEvent,
        message: String,
        throwable: Throwable?,
        fields: Map<String, Any?>,
    ) {
        log(LogLevel.ERROR, component, event, message, throwable, fields)
    }

    /** Under the lock: no line is written, and no file moves up a number, while they are read. */
    override fun copy(): Path? {
        if (!config.toFile) return null
        val target = Path(logDirectory, COPY_NAME)
        synchronized(writeLock) {
            SystemFileSystem.createDirectories(logDirectory)
            SystemFileSystem.sink(target).buffered().use { copy ->
                for (n in config.fileCount - 1 downTo 0) {
                    if (!SystemFileSystem.exists(numbered(n))) continue
                    SystemFileSystem.source(numbered(n)).buffered().use { it.transferTo(copy) }
                }
            }
        }
        return target
    }

    override fun close() {
        synchronized(writeLock) { closeFile() }
    }

    private fun log(
        level: LogLevel,
        component: LogComponent,
        event: LogEvent,
        message: String,
        throwable: Throwable?,
        fields: Map<String, Any?>,
    ) {
        if (level < config.minLevel) return

        val ts = logTimestamp(Clock.System.now())
        val tags = "[$component][$level][$event]"
        val fieldsPart = formatFields(fields)
        val line = if (fieldsPart.isEmpty()) "$ts $tags $message" else "$ts $tags $message | $fieldsPart"
        val output = if (throwable == null) line else line + "\n" + throwable.stackTraceToString().trimEnd()

        synchronized(writeLock) {
            if (config.toConsole) console(level, output)
            if (config.toFile) writeToFile(output)
        }
    }

    private fun writeToFile(output: String) {
        val bytes = (output + "\n").encodeToByteArray()
        try {
            if (out != null && fileBytes + bytes.size > config.maxFileBytes) rotate()
            val sink = out ?: open()
            sink.write(bytes)
            sink.flush()
            fileBytes += bytes.size
        } catch (e: IOException) {
            // Logging never fails the app. The next line reopens the file (the directory may have been wiped).
            closeFile()
            if (config.toConsole) console(LogLevel.WARN, "[FileAppLogger] dropped log line: ${e.message}")
        }
    }

    private fun open(): Sink {
        SystemFileSystem.createDirectories(logDirectory)
        fileBytes = SystemFileSystem.metadataOrNull(logFile)?.size ?: 0
        return SystemFileSystem.sink(logFile, append = true).buffered().also { out = it }
    }

    /**
     * `yapyap.log.(n-1)` is deleted, every other file moves up one number, and a new `yapyap.log` follows. When the
     * system refuses (Windows, for a file another program has open), the current file is written on.
     */
    private fun rotate() {
        closeFile()
        try {
            val last = config.fileCount - 1
            SystemFileSystem.delete(numbered(last), mustExist = false)
            for (n in last - 1 downTo 0) {
                if (SystemFileSystem.exists(numbered(n))) SystemFileSystem.atomicMove(numbered(n), numbered(n + 1))
            }
        } catch (e: IOException) {
            if (config.toConsole) console(LogLevel.WARN, "[FileAppLogger] log not rotated: ${e.message}")
        }
    }

    private fun numbered(n: Int) = if (n == 0) logFile else Path(logDirectory, "$FILE_NAME.$n")

    private fun closeFile() {
        runCatching { out?.close() }
        out = null
        fileBytes = 0
    }

    private fun formatFields(fields: Map<String, Any?>): String {
        if (fields.isEmpty()) return ""
        return fields.entries.joinToString(", ") { (k, v) -> "$k=${v ?: "null"}" }
    }

    companion object {
        const val FILE_NAME = "yapyap.log"
        private const val COPY_NAME = "yapyap-copy.log"
    }
}

/** [instant] in UTC with exactly three fraction digits, which `Instant.toString` leaves out when they are zero. */
internal fun logTimestamp(instant: Instant): String {
    val text = Instant.fromEpochMilliseconds(instant.toEpochMilliseconds()).toString()
    return if ('.' in text) text else text.removeSuffix("Z") + ".000Z"
}
