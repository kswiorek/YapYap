package org.yapyap.orchestrator.runtime.message

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import kotlin.uuid.Uuid

/**
 * The in-memory reports of file sends (design §10): one entry per send id, from the moment
 * `sendMessage` accepts the files until the GUI acknowledges the report. A report is never removed
 * on success or on a timer; [acknowledge] removes it, cancelling the job only while it is still
 * preparing.
 */
internal class OutgoingSends {
    private val jobsMutex = Mutex()
    private val jobs = mutableMapOf<Uuid, Job>()
    private var closed = false
    private val _sends = MutableStateFlow<Map<Uuid, OutgoingSend>>(emptyMap())
    val sends: StateFlow<Map<Uuid, OutgoingSend>> = _sends.asStateFlow()

    /**
     * Registers [send] and starts [block] as its own job, so every send owns its report and job.
     * The registration is not cancellable: a send whose caller is cancelled mid-call must not
     * leave an unreachable report behind. A send arriving after [clear] is dropped.
     */
    suspend fun launch(scope: CoroutineScope, send: OutgoingSend, block: suspend () -> Unit) =
        withContext(NonCancellable) {
            val job = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    block()
                } finally {
                    jobsMutex.withLock { jobs.remove(send.sendId) }
                }
            }
            val accepted = jobsMutex.withLock {
                if (closed) {
                    false
                } else {
                    _sends.update { it + (send.sendId to send) }
                    jobs[send.sendId] = job
                    true
                }
            }
            if (!accepted) {
                job.cancel()
                AppLog.warn(
                    component = LogComponent.MESSAGING,
                    event = LogEvent.APPEND_REFUSED,
                    message = "File send dropped — messaging is stopped",
                    fields = mapOf("sendId" to send.sendId, "roomId" to send.roomId),
                )
                return@withContext
            }
            job.start()
            if (job.isCancelled) {
                // The service scope was already cancelled (shutdown without stop): nothing will run.
                jobsMutex.withLock { jobs.remove(send.sendId) }
                _sends.update { it - send.sendId }
            }
        }

    /** An atomic update of one report; a removed report is left alone. */
    fun update(sendId: Uuid, transform: (OutgoingSend) -> OutgoingSend) {
        _sends.update { current -> current[sendId]?.let { current + (sendId to transform(it)) } ?: current }
    }

    /** Per-file progress: updates only the report's file at [index]. */
    fun updateFile(sendId: Uuid, index: Int, hashedBytes: Long, totalBytes: Long) {
        update(sendId) { send ->
            val file = send.files.getOrNull(index) ?: return@update send
            val files = send.files.toMutableList()
            files[index] = file.copy(hashedBytes = hashedBytes, totalBytes = totalBytes)
            send.copy(files = files)
        }
    }

    /** Removes a finished report, or cancels a still-preparing send and removes it. Idempotent. */
    suspend fun acknowledge(sendId: Uuid) {
        val job = jobsMutex.withLock { jobs.remove(sendId) }
        job?.cancel()
        _sends.update { it - sendId }
    }

    /** Clears every report, cancelling any send still preparing. No send starts afterwards. */
    suspend fun clear() {
        val active = jobsMutex.withLock {
            closed = true
            val current = jobs.values.toList()
            jobs.clear()
            current
        }
        active.forEach { it.cancel() }
        _sends.value = emptyMap()
    }
}
