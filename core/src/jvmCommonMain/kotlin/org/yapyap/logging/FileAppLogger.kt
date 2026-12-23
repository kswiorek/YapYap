package org.yapyap.logging

import kotlinx.io.files.Path
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * How a [FileAppLogger] writes: lines below [minLevel] are dropped; [toFile] and [toConsole] pick the outputs (a relay
 * under systemd writes to the console only, journald keeps it); the file rotates at [maxFileBytes], keeping
 * [fileCount] files (`yapyap.log`, `yapyap.log.1`, …), the oldest deleted. Local mechanics, chosen by the platform.
 */
internal data class LogConfig(
    val minLevel: LogLevel = LogLevel.INFO,
    val toFile: Boolean = true,
    val toConsole: Boolean = true,
    val maxFileBytes: Long = 10L * 1024 * 1024,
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
 * (standard output on the desktop, logcat on Android), as [config] says. The file stays open between lines; each line
 * is flushed to the OS at once (no fsync: the page cache batches the disk writes) so nothing is lost on a crash.
 * [close] releases the file; [AppLog] closes the logger it replaces.
 */
internal class FileAppLogger(
    logDirectory: Path,
    private val config: LogConfig = LogConfig(),
    private val console: (LogLevel, String) -> Unit,
) : AppLogger {

    private val directory = File(logDirectory.toString())
    private val logFile = File(directory, FILE_NAME)
    private val writeLock = Any()
    private var out: OutputStream? = null
    private var fileBytes = 0L

    private val timestampFormatter: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSX").withZone(ZoneOffset.UTC)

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

        val ts = timestampFormatter.format(Instant.now())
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
        val bytes = (output + "\n").toByteArray(Charsets.UTF_8)
        try {
            if (out != null && fileBytes + bytes.size > config.maxFileBytes) rotate()
            val stream = out ?: open()
            stream.write(bytes)
            stream.flush()
            fileBytes += bytes.size
        } catch (e: IOException) {
            // Logging never fails the app. The next line reopens the file (the directory may have been wiped).
            closeFile()
            if (config.toConsole) console(LogLevel.WARN, "[FileAppLogger] dropped log line: ${e.message}")
        }
    }

    private fun open(): OutputStream {
        directory.mkdirs()
        fileBytes = logFile.length()
        return BufferedOutputStream(FileOutputStream(logFile, true)).also { out = it }
    }

    /** `yapyap.log.(n-1)` is deleted, every other file moves up one number, and a new `yapyap.log` follows. */
    private fun rotate() {
        closeFile()
        val last = config.fileCount - 1
        if (last == 0) {
            logFile.delete()
            return
        }
        rotated(last).delete()
        for (n in last - 1 downTo 1) rotated(n).renameTo(rotated(n + 1))
        logFile.renameTo(rotated(1))
    }

    private fun rotated(n: Int) = File(directory, "$FILE_NAME.$n")

    private fun closeFile() {
        runCatching { out?.close() }
        out = null
        fileBytes = 0
    }

    private fun formatFields(fields: Map<String, Any?>): String {
        if (fields.isEmpty()) return ""
        return fields.entries.joinToString(", ") { (k, v) -> "$k=${v ?: "null"}" }
    }

    private companion object {
        const val FILE_NAME = "yapyap.log"
    }
}
