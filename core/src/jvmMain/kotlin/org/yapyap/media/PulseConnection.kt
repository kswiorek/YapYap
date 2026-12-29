package org.yapyap.media

import com.sun.jna.Pointer

/**
 * A connected context on a threaded main loop of its own; [close] disconnects and frees both. [lost] is called on the
 * loop's thread when the server goes away after that.
 */
internal class PulseConnection(private val lost: () -> Unit = {}) : AutoCloseable {
    val pa: PulseLibrary = PulseLibrary.instance
    private val loop: Pointer = checkNotNull(pa.pa_threaded_mainloop_new()) { "pa_threaded_mainloop_new failed" }
    val context: Pointer
    private var ready = false
    private val onState = ContextNotifyCallback { changed, _ ->
        if (ready && changed != null && pa.pa_context_get_state(changed) in PA_CONTEXT_GONE) lost()
        pa.pa_threaded_mainloop_signal(loop, 0)
    }

    init {
        val created = pa.pa_context_new(pa.pa_threaded_mainloop_get_api(loop), "YapYap")
        if (created == null) pa.pa_threaded_mainloop_free(loop)
        context = checkNotNull(created) { "pa_context_new failed" }
        try {
            pa.pa_context_set_state_callback(context, onState, null)
            check(pa.pa_context_connect(context, null, 0, null) >= 0) { "pa_context_connect failed" }
            check(pa.pa_threaded_mainloop_start(loop) >= 0) { "pa_threaded_mainloop_start failed" }
            locked {
                while (true) {
                    val state = pa.pa_context_get_state(context)
                    if (state == PA_CONTEXT_READY) break
                    check(state !in PA_CONTEXT_GONE) { "No sound server to connect to" }
                    pa.pa_threaded_mainloop_wait(loop)
                }
                ready = true
            }
        } catch (e: Throwable) {
            close()
            throw e
        }
    }

    fun <T> locked(block: () -> T): T {
        pa.pa_threaded_mainloop_lock(loop)
        try {
            return block()
        } finally {
            pa.pa_threaded_mainloop_unlock(loop)
        }
    }

    /** Has [onEvent] called on the loop's thread for what [mask] names from here on. Runs under the lock. */
    fun subscribe(mask: Int, onEvent: SubscribeCallback) {
        pa.pa_context_set_subscribe_callback(context, onEvent, null)
        release(pa.pa_context_subscribe(context, mask, null, null))
    }

    /** Drops our reference to [operation], which runs its course: what it answers goes to its own callback. */
    fun release(operation: Pointer?) {
        operation?.let(pa::pa_operation_unref)
    }

    /** Every sink input now. */
    fun sinkInputs(): List<SinkInput> = locked {
        val found = mutableListOf<SinkInput>()
        val onInfo = SinkInputInfoCallback { _, info, eol, _ ->
            if (eol == 0 && info != null) found += readSinkInput(pa, info) else pa.pa_threaded_mainloop_signal(loop, 0)
        }
        val operation = checkNotNull(pa.pa_context_get_sink_input_info_list(context, onInfo, null)) {
            "pa_context_get_sink_input_info_list failed"
        }
        try {
            while (pa.pa_operation_get_state(operation) == PA_OPERATION_RUNNING) pa.pa_threaded_mainloop_wait(loop)
        } finally {
            pa.pa_operation_unref(operation)
        }
        found
    }

    override fun close() {
        locked {
            pa.pa_context_set_subscribe_callback(context, null, null)
            pa.pa_context_set_state_callback(context, null, null)
            pa.pa_context_disconnect(context)
        }
        pa.pa_threaded_mainloop_stop(loop)
        pa.pa_context_unref(context)
        pa.pa_threaded_mainloop_free(loop)
    }
}

/** One sink input as listed: its index, the process playing it (when it says) and the app's name. */
internal data class SinkInput(val index: Int, val pid: Long?, val appName: String)

internal fun readSinkInput(pa: PulseLibrary, pointer: Pointer): SinkInput {
    val info = SinkInputInfo(pointer).apply { read() }
    val props = info.proplist
    fun prop(key: String): String? =
        props?.let { pa.pa_proplist_gets(it, key) }?.getString(0, "UTF-8")?.takeIf { it.isNotBlank() }
    return SinkInput(
        index = info.index,
        pid = prop("application.process.id")?.toLongOrNull(),
        appName = prop("application.name") ?: prop("application.process.binary") ?: info.name?.getString(0, "UTF-8")
        ?: "?",
    )
}
