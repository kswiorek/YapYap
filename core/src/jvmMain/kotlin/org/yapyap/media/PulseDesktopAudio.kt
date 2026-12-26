package org.yapyap.media

import com.sun.jna.Callback
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.NativeLong
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.ptr.NativeLongByReference
import com.sun.jna.ptr.PointerByReference
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.logging.LogLevel
import org.yapyap.logging.guarded

/**
 * Desktop sound on Linux through libpulse (PulseAudio, and PipeWire through its Pulse layer). Each app's playback
 * is a sink input; we record one monitor stream per sink input we want (`pa_stream_set_monitor_stream`), so the
 * rest of the desktop, our own call playout included, never enters the capture, and mix them in a [BlockMixer].
 * Sink inputs coming and going are followed through the server's events.
 */
internal class PulseDesktopAudio(private val config: MediaConfig) : DesktopAudioCapture {
    override fun apps(own: ProcessHandle): List<AudioApp> = PulseConnection().use { connection ->
        connection.sinkInputs()
            .filter { it.pid != null && !isYapYap(it.pid, own) }
            .groupBy { it.pid!! }
            .map { (pid, inputs) -> AudioApp(AudioAppId(pid.toString()), inputs.first().appName) }
            .sortedBy { it.name.lowercase() }
    }

    override fun start(
        target: DesktopAudio,
        own: ProcessHandle,
        ended: () -> Unit,
        blocks: (ByteArray) -> Unit,
    ): AutoCloseable =
        PulseCapture(target, own, ended, blocks, config)
}

/** One sink input as listed: its index, the process playing it (when it says) and the app's name. */
private data class SinkInput(val index: Int, val pid: Long?, val appName: String)

/**
 * A capture following the server's sink inputs. Everything on the Pulse side runs on the threaded main loop's
 * thread (its callbacks) or under its lock; the mixer thread only reads the inputs' buffers.
 */
private class PulseCapture(
    private val target: DesktopAudio,
    private val own: ProcessHandle,
    ended: () -> Unit,
    blocks: (ByteArray) -> Unit,
    config: MediaConfig,
) : AutoCloseable {
    private val mixer = BlockMixer(blocks, config)
    private val connection = try {
        PulseConnection(lost = ended)
    } catch (e: Throwable) {
        mixer.close()
        throw e
    }
    private val pa = connection.pa
    private val recording = mutableMapOf<Int, Recording>()

    private val onEvent = SubscribeCallback { _, type, index, _ ->
        guarded(
        LogComponent.MEDIA,
        LogEvent.MEDIA_SOURCE_FAILED,
        "Desktop sound capture callback failed",
        level = LogLevel.WARN,
    ) {
            if (type and PA_SUBSCRIPTION_EVENT_FACILITY_MASK != PA_SUBSCRIPTION_EVENT_SINK_INPUT) return@guarded
            when (type and PA_SUBSCRIPTION_EVENT_TYPE_MASK) {
                PA_SUBSCRIPTION_EVENT_REMOVE -> recording.remove(index)?.stop()
                else -> pa.pa_context_get_sink_input_info(connection.context, index, onInfo, null)
                    ?.let(pa::pa_operation_unref)
            }
        }
    }

    private val onInfo = SinkInputInfoCallback { _, info, eol, _ ->
        guarded(
        LogComponent.MEDIA,
        LogEvent.MEDIA_SOURCE_FAILED,
        "Desktop sound capture callback failed",
        level = LogLevel.WARN,
    ) {
            if (eol != 0 || info == null) return@guarded
            val input = readSinkInput(pa, info)
            // YapYap's own playout never: it would echo the call back to the others.
            val wanted = input.pid != null && !isYapYap(input.pid, own) && when (target) {
                DesktopAudio.AllButOurs -> true
                is DesktopAudio.App -> target.app.value.toLongOrNull()?.let { descendsFrom(input.pid, it) } == true
            }
            if (wanted && input.index !in recording) {
                recording[input.index] = Recording(input.index)
            } else if (!wanted) {
                recording.remove(input.index)?.stop()
            }
        }
    }

    init {
        try {
            connection.locked {
                pa.pa_context_set_subscribe_callback(connection.context, onEvent, null)
                pa.pa_context_subscribe(connection.context, PA_SUBSCRIPTION_MASK_SINK_INPUT, null, null)
                    ?.let(pa::pa_operation_unref)
                pa.pa_context_get_sink_input_info_list(connection.context, onInfo, null)?.let(pa::pa_operation_unref)
            }
        } catch (e: Throwable) {
            close()
            throw e
        }
    }

    override fun close() {
        connection.locked {
            pa.pa_context_set_subscribe_callback(connection.context, null, null)
            recording.values.forEach { it.stop() }
            recording.clear()
        }
        connection.close()
        mixer.close()
    }

    /** One sink input's monitor stream, feeding a mixer input. */
    private inner class Recording(index: Int) {
        private val input = mixer.input()
        private val stream: Pointer
        private val data = PointerByReference()
        private val length = NativeLongByReference()
        private var chunk = ByteArray(0)

        private val onRead = StreamRequestCallback { stream, _, _ ->
            guarded(
        LogComponent.MEDIA,
        LogEvent.MEDIA_SOURCE_FAILED,
        "Desktop sound capture callback failed",
        level = LogLevel.WARN,
    ) {
                while (pa.pa_stream_readable_size(stream).toLong() > 0) {
                    if (pa.pa_stream_peek(stream, data, length) < 0) return@guarded
                    val size = length.value.toInt()
                    if (size == 0) return@guarded
                    data.value?.let { pointer ->
                        if (chunk.size < size) chunk = ByteArray(size)
                        pointer.read(0, chunk, 0, size)
                        input.write(chunk, size)
                    }
                    pa.pa_stream_drop(stream)
                }
            }
        }

        init {
            val spec = SampleSpec().apply {
                format = PA_SAMPLE_S16LE
                rate = SAMPLE_RATE
                channels = CHANNELS.toByte()
            }
            stream = checkNotNull(pa.pa_stream_new(connection.context, "YapYap stream audio", spec, null)) {
                "pa_stream_new failed"
            }
            pa.pa_stream_set_monitor_stream(stream, index)
            pa.pa_stream_set_read_callback(stream, onRead, null)
            val attr = BufferAttr().apply {
                maxlength = -1
                tlength = -1
                prebuf = -1
                minreq = -1
                fragsize = BLOCK_BYTES
            }
            if (pa.pa_stream_connect_record(stream, null, attr, PA_STREAM_ADJUST_LATENCY) < 0) {
                pa.pa_stream_set_read_callback(stream, null, null)
                pa.pa_stream_unref(stream)
                input.close()
                error("pa_stream_connect_record failed for sink input $index")
            }
        }

        /** On the loop's thread or under its lock. */
        fun stop() {
            pa.pa_stream_set_read_callback(stream, null, null)
            pa.pa_stream_disconnect(stream)
            pa.pa_stream_unref(stream)
            input.close()
        }
    }
}

/**
 * A connected context on a threaded main loop of its own; [close] disconnects and frees both. [lost] is called on the
 * loop's thread when the server goes away after that.
 */
private class PulseConnection(private val lost: () -> Unit = {}) : AutoCloseable {
    val pa: PulseLibrary = PulseLibrary.instance
    private val loop: Pointer = checkNotNull(pa.pa_threaded_mainloop_new()) { "pa_threaded_mainloop_new failed" }
    val context: Pointer
    private var ready = false
    private val onState = ContextNotifyCallback { context, _ ->
        if (ready && context != null && pa.pa_context_get_state(context) in PA_CONTEXT_GONE) lost()
        pa.pa_threaded_mainloop_signal(loop, 0)
    }

    init {
        context = checkNotNull(pa.pa_context_new(pa.pa_threaded_mainloop_get_api(loop), "YapYap")) {
            pa.pa_threaded_mainloop_free(loop)
            "pa_context_new failed"
        }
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
            pa.pa_context_set_state_callback(context, null, null)
            pa.pa_context_disconnect(context)
        }
        pa.pa_threaded_mainloop_stop(loop)
        pa.pa_context_unref(context)
        pa.pa_threaded_mainloop_free(loop)
    }
}

private fun readSinkInput(pa: PulseLibrary, pointer: Pointer): SinkInput {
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

@Suppress("FunctionName")
internal interface PulseLibrary : Library {
    fun pa_threaded_mainloop_new(): Pointer?
    fun pa_threaded_mainloop_start(m: Pointer): Int
    fun pa_threaded_mainloop_stop(m: Pointer)
    fun pa_threaded_mainloop_free(m: Pointer)
    fun pa_threaded_mainloop_lock(m: Pointer)
    fun pa_threaded_mainloop_unlock(m: Pointer)
    fun pa_threaded_mainloop_wait(m: Pointer)
    fun pa_threaded_mainloop_signal(m: Pointer, waitForAccept: Int)
    fun pa_threaded_mainloop_get_api(m: Pointer): Pointer

    fun pa_context_new(api: Pointer, name: String): Pointer?
    fun pa_context_set_state_callback(c: Pointer, cb: ContextNotifyCallback?, userdata: Pointer?)
    fun pa_context_connect(c: Pointer, server: String?, flags: Int, api: Pointer?): Int
    fun pa_context_get_state(c: Pointer): Int
    fun pa_context_disconnect(c: Pointer)
    fun pa_context_unref(c: Pointer)
    fun pa_context_set_subscribe_callback(c: Pointer, cb: SubscribeCallback?, userdata: Pointer?)
    fun pa_context_subscribe(c: Pointer, mask: Int, cb: Pointer?, userdata: Pointer?): Pointer?
    fun pa_context_get_sink_input_info_list(c: Pointer, cb: SinkInputInfoCallback, userdata: Pointer?): Pointer?
    fun pa_context_get_sink_input_info(c: Pointer, idx: Int, cb: SinkInputInfoCallback, userdata: Pointer?): Pointer?

    fun pa_operation_get_state(o: Pointer): Int
    fun pa_operation_unref(o: Pointer)
    fun pa_proplist_gets(p: Pointer, key: String): Pointer?

    fun pa_stream_new(c: Pointer, name: String, ss: SampleSpec, map: Pointer?): Pointer?
    fun pa_stream_set_monitor_stream(s: Pointer, sinkInputIdx: Int): Int
    fun pa_stream_set_read_callback(s: Pointer, cb: StreamRequestCallback?, userdata: Pointer?)
    fun pa_stream_connect_record(s: Pointer, dev: String?, attr: BufferAttr?, flags: Int): Int
    fun pa_stream_readable_size(s: Pointer): NativeLong
    fun pa_stream_peek(s: Pointer, data: PointerByReference, nbytes: NativeLongByReference): Int
    fun pa_stream_drop(s: Pointer): Int
    fun pa_stream_disconnect(s: Pointer): Int
    fun pa_stream_unref(s: Pointer)

    companion object {
        val instance: PulseLibrary by lazy { Native.load("pulse", PulseLibrary::class.java) }
    }
}

internal fun interface ContextNotifyCallback : Callback {
    fun invoke(c: Pointer?, userdata: Pointer?)
}

internal fun interface SubscribeCallback : Callback {
    fun invoke(c: Pointer?, type: Int, index: Int, userdata: Pointer?)
}

internal fun interface SinkInputInfoCallback : Callback {
    fun invoke(c: Pointer?, info: Pointer?, eol: Int, userdata: Pointer?)
}

internal fun interface StreamRequestCallback : Callback {
    fun invoke(s: Pointer, nbytes: NativeLong, userdata: Pointer?)
}

@Structure.FieldOrder("format", "rate", "channels")
internal class SampleSpec : Structure() {
    @JvmField
    var format: Int = 0
    @JvmField
    var rate: Int = 0
    @JvmField
    var channels: Byte = 0
}

@Structure.FieldOrder("maxlength", "tlength", "prebuf", "minreq", "fragsize")
internal class BufferAttr : Structure() {
    @JvmField
    var maxlength: Int = 0
    @JvmField
    var tlength: Int = 0
    @JvmField
    var prebuf: Int = 0
    @JvmField
    var minreq: Int = 0
    @JvmField
    var fragsize: Int = 0
}

@Structure.FieldOrder("channels", "map")
internal class ChannelMap : Structure() {
    @JvmField
    var channels: Byte = 0
    @JvmField
    var map: IntArray = IntArray(PA_CHANNELS_MAX)
}

@Structure.FieldOrder("channels", "values")
internal class CVolume : Structure() {
    @JvmField
    var channels: Byte = 0
    @JvmField
    var values: IntArray = IntArray(PA_CHANNELS_MAX)
}

/** `pa_sink_input_info` up to the fields we read (introspect.h); later fields are never touched. */
@Structure.FieldOrder(
    "index", "name", "ownerModule", "client", "sink", "sampleSpec", "channelMap", "volume",
    "bufferUsec", "sinkUsec", "resampleMethod", "driver", "mute", "proplist",
)
internal class SinkInputInfo(pointer: Pointer) : Structure(pointer) {
    @JvmField
    var index: Int = 0
    @JvmField
    var name: Pointer? = null
    @JvmField
    var ownerModule: Int = 0
    @JvmField
    var client: Int = 0
    @JvmField
    var sink: Int = 0
    @JvmField
    var sampleSpec: SampleSpec = SampleSpec()
    @JvmField
    var channelMap: ChannelMap = ChannelMap()
    @JvmField
    var volume: CVolume = CVolume()
    @JvmField
    var bufferUsec: Long = 0
    @JvmField
    var sinkUsec: Long = 0
    @JvmField
    var resampleMethod: Pointer? = null
    @JvmField
    var driver: Pointer? = null
    @JvmField
    var mute: Int = 0
    @JvmField
    var proplist: Pointer? = null
}

private const val PA_CHANNELS_MAX = 32
private const val PA_SAMPLE_S16LE = 3
private const val PA_CONTEXT_READY = 4

// PA_CONTEXT_FAILED and PA_CONTEXT_TERMINATED.
private val PA_CONTEXT_GONE = 5..6
private const val PA_OPERATION_RUNNING = 0
private const val PA_STREAM_ADJUST_LATENCY = 0x2000
private const val PA_SUBSCRIPTION_MASK_SINK_INPUT = 0x0004
private const val PA_SUBSCRIPTION_EVENT_SINK_INPUT = 0x0002
private const val PA_SUBSCRIPTION_EVENT_FACILITY_MASK = 0x000F
private const val PA_SUBSCRIPTION_EVENT_REMOVE = 0x0020
private const val PA_SUBSCRIPTION_EVENT_TYPE_MASK = 0x0030
