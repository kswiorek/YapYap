package org.yapyap.media

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration

/**
 * Runs the native media calls one after the other on [nativeContext], in the order they were queued, since any of them
 * can block for as long as the platform's audio system does. A call that fails is logged and the next one runs.
 *
 * A watchdog times them: one still running after its limit, by default [stallAfter], makes media [stalled].
 */
internal class MediaQueue(
    scope: CoroutineScope,
    nativeContext: CoroutineContext,
    private val stallAfter: Duration,
) {
    private val calls = Channel<QueuedCall>(Channel.UNLIMITED)

    // The running call, a new value per call so the watchdog times each one afresh; null while idle.
    private val running = MutableStateFlow<RunningCall?>(null)
    private val stalledFlow = MutableStateFlow(false)

    /** Whether the running call has not returned within its limit; false again if it does after all. */
    val stalled: StateFlow<Boolean> = stalledFlow.asStateFlow()

    private val worker = scope.launch(nativeContext) {
        var started = 0L
        for ((limit, call) in calls) {
            running.value = RunningCall(++started, limit)
            try {
                failingAs({ e ->
                    AppLog.warn(
                        component = LogComponent.MEDIA,
                        event = LogEvent.MEDIA_SOURCE_FAILED,
                        message = "Native media call failed",
                        fields = mapOf("error" to e.toString()),
                    )
                }) { call() }
            } finally {
                running.value = null
            }
        }
    }

    private val watchdog = scope.launch {
        running.collectLatest { call ->
            stalledFlow.value = false
            call ?: return@collectLatest
            delay(call.limit)
            stalledFlow.value = true
            AppLog.error(
                component = LogComponent.MEDIA,
                event = LogEvent.MEDIA_NATIVE_STALLED,
                message = "A native media call has not returned; media is stuck until restart",
                fields = mapOf("after" to call.limit.toString()),
            )
        }
    }

    /** Queues [call] without waiting for it; false once the queue is closed. */
    fun later(limit: Duration = stallAfter, call: suspend () -> Unit): Boolean =
        calls.trySend(QueuedCall(limit, call)).isSuccess

    /**
     * Queues [call] and returns its result; [failed] once the queue is closed. A result its caller stopped waiting for
     * (cancelled) goes to [abandon], so a device opened for nobody does not stay open.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun <T> run(
        failed: T,
        abandon: (T) -> Unit = {},
        limit: Duration = stallAfter,
        call: suspend () -> T,
    ): T {
        val result = CompletableDeferred<T>()
        val queued = later(limit) {
            val value = try {
                call()
            } catch (e: Throwable) {
                result.completeExceptionally(e)
                throw e
            }
            if (!result.complete(value)) abandon(value)
        }
        if (!queued) return failed
        return try {
            result.await()
        } catch (e: CancellationException) {
            // Either the queue sees us gone and abandons its result, or it had finished and we abandon it here.
            if (!result.completeExceptionally(e)) abandon(result.getCompleted())
            throw e
        }
    }

    /**
     * Takes no more calls and waits for those queued: true once all ran, false when one stalled first, after which none
     * behind it ever runs.
     */
    suspend fun close(): Boolean {
        calls.close()
        val drained = coroutineScope {
            val stall = async { stalledFlow.first { it } }
            select {
                worker.onJoin { true }
                stall.onAwait { false }
            }.also { stall.cancel() }
        }
        watchdog.cancel()
        return drained
    }

    /** A call queued with how long it may run before media counts as stalled. */
    private data class QueuedCall(val limit: Duration, val call: suspend () -> Unit)

    /** The running call: [seq] tells two calls with the same [limit] apart. */
    private data class RunningCall(val seq: Long, val limit: Duration)
}
