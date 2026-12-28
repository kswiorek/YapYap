package org.yapyap.config

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import java.io.IOException
import java.nio.file.ClosedWatchServiceException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.StandardWatchEventKinds.ENTRY_CREATE
import java.nio.file.StandardWatchEventKinds.ENTRY_DELETE
import java.nio.file.StandardWatchEventKinds.ENTRY_MODIFY
import java.nio.file.WatchService
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Watches [configFile] through the system's file events and, where the system gives none (Linux allows each user only so
 * many watches), by looking at it every [pollInterval]. [openWatchService] is where the events come from.
 */
internal class JvmConfigFileWatcher(
    configFile: Path,
    private val openWatchService: () -> WatchService = { FileSystems.getDefault().newWatchService() },
    private val pollInterval: Duration = 10.seconds,
) : ConfigFileWatcher {
    private val file = java.nio.file.Path.of(configFile.toString()).toAbsolutePath()

    @OptIn(FlowPreview::class)
    override fun changes(): Flow<Unit> = events().debounce(200.milliseconds).catch { error ->
        if (error !is IOException) throw error
        AppLog.warn(
            component = LogComponent.CONFIG,
            event = LogEvent.CONFIG_WATCH_FAILED,
            message = "The system does not report changes of a config file; looking at it from time to time instead",
            fields = mapOf("file" to file, "reason" to error.toString()),
        )
        emitAll(polled())
    }

    private fun events(): Flow<Unit> = callbackFlow {
        val watchService = withContext(Dispatchers.IO) {
            openWatchService().also { service ->
                try {
                    file.parent.register(service, ENTRY_CREATE, ENTRY_MODIFY, ENTRY_DELETE)
                } catch (e: IOException) {
                    service.close()
                    throw e
                }
            }
        }
        trySend(Unit)

        launch(Dispatchers.IO) {
            try {
                while (true) {
                    val key = watchService.take()
                    val changed = key.pollEvents().any { event ->
                        (event.context() as? java.nio.file.Path) == file.fileName
                    }
                    if (changed) trySend(Unit)
                    if (!key.reset()) {
                        close(IOException("${file.parent} can no longer be watched"))
                        break
                    }
                }
            } catch (_: ClosedWatchServiceException) {
                // watch service closed on cancellation
            }
        }

        awaitClose { watchService.close() }
    }

    private fun polled(): Flow<Unit> = flow {
        while (true) {
            emit(stamp())
            delay(pollInterval)
        }
    }.flowOn(Dispatchers.IO).distinctUntilChanged().map { }

    /** What changes with the file's content: when it was written and its size, or null while it can't be looked at. */
    private fun stamp(): Pair<Long, Long>? = try {
        Files.getLastModifiedTime(file).toMillis() to Files.size(file)
    } catch (_: IOException) {
        null
    }
}
