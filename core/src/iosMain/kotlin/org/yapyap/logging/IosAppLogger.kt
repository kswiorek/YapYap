@file:OptIn(InternalCoroutinesApi::class, BetaInteropApi::class)

package org.yapyap.logging

import kotlinx.cinterop.BetaInteropApi
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.internal.SynchronizedObject
import kotlinx.coroutines.internal.synchronized
import kotlinx.io.IOException
import kotlinx.io.Sink
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import platform.Foundation.NSLog
import platform.Foundation.NSString
import platform.Foundation.create
import kotlin.time.Clock

/**
 * Writes each line, timestamped in UTC, to `yapyap.log` in [logDirectory] and to the system log, as the other
 * platforms' `FileAppLogger` does: debug lines are dropped, each line is flushed to the OS at once, and the file
 * rotates at [maxFileBytes], keeping [fileCount] files (`yapyap.log`, `yapyap.log.1`, …).
 */
internal class IosAppLogger(
    private val logDirectory: Path,
    private val maxFileBytes: Long = 10L * 1024 * 1024,
    private val fileCount: Int = 3,
) : AppLogger {
    init {
        require(maxFileBytes > 0) { "maxFileBytes must be positive" }
        require(fileCount >= 1) { "fileCount must be at least 1" }
    }

    private val writeLock = SynchronizedObject()
    private val logFile = file(0)
    private var out: Sink? = null
    private var fileBytes = 0L

    override fun debug(component: LogComponent, event: LogEvent, message: String, fields: Map<String, Any?>) = Unit

    override fun info(component: LogComponent, event: LogEvent, message: String, fields: Map<String, Any?>) =
        log(LogLevel.INFO, component, event, message, null, fields)

    override fun warn(component: LogComponent, event: LogEvent, message: String, fields: Map<String, Any?>) =
        log(LogLevel.WARN, component, event, message, null, fields)

    override fun error(
        component: LogComponent,
        event: LogEvent,
        message: String,
        throwable: Throwable?,
        fields: Map<String, Any?>,
    ) = log(LogLevel.ERROR, component, event, message, throwable, fields)

    override fun close() = synchronized(writeLock) { closeFile() }

    private fun log(
        level: LogLevel,
        component: LogComponent,
        event: LogEvent,
        message: String,
        throwable: Throwable?,
        fields: Map<String, Any?>,
    ) {
        val line = buildString {
            append("[$component][$level][$event] $message")
            if (fields.isNotEmpty()) append(fields.entries.joinToString(prefix = " | ") { (k, v) -> "$k=$v" })
            if (throwable != null) append("\n").append(throwable.stackTraceToString().trimEnd())
        }
        // The system log stamps its lines itself.
        systemLog(line)
        synchronized(writeLock) { writeToFile("${Clock.System.now()} $line\n".encodeToByteArray()) }
    }

    private fun writeToFile(bytes: ByteArray) {
        try {
            if (out != null && fileBytes + bytes.size > maxFileBytes) rotate()
            val sink = out ?: open()
            sink.write(bytes)
            sink.flush()
            fileBytes += bytes.size
        } catch (e: IOException) {
            // Logging never fails the app. The next line reopens the file (the directory may have been wiped).
            closeFile()
            systemLog("Dropped a log line: ${e.message}")
        }
    }

    private fun open(): Sink {
        SystemFileSystem.createDirectories(logDirectory)
        fileBytes = SystemFileSystem.metadataOrNull(logFile)?.size ?: 0
        return SystemFileSystem.sink(logFile, append = true).buffered().also { out = it }
    }

    /** The last file is deleted, every other one moves up one number, and a new `yapyap.log` follows. */
    private fun rotate() {
        closeFile()
        SystemFileSystem.delete(file(fileCount - 1), mustExist = false)
        for (n in fileCount - 2 downTo 0) {
            if (SystemFileSystem.exists(file(n))) SystemFileSystem.atomicMove(file(n), file(n + 1))
        }
    }

    private fun file(n: Int) = Path(logDirectory, if (n == 0) FILE_NAME else "$FILE_NAME.$n")

    private fun closeFile() {
        runCatching { out?.close() }
        out = null
        fileBytes = 0
    }

    /** A Kotlin string goes to a variadic function as a C string, which `%@` would take for an object and crash on. */
    private fun systemLog(line: String) = NSLog("%@", NSString.create(string = line))

    private companion object {
        const val FILE_NAME = "yapyap.log"
    }
}
