package org.yapyap.media

import com.sun.jna.Callback
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.NativeLong
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.ptr.NativeLongByReference
import com.sun.jna.ptr.PointerByReference

/** The part of libpulse we use, named as there. */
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

    fun pa_context_move_sink_input_by_name(c: Pointer, idx: Int, sink: String, cb: Pointer?, userdata: Pointer?): Pointer?
    fun pa_context_get_source_output_info_list(c: Pointer, cb: SourceOutputInfoCallback, userdata: Pointer?): Pointer?
    fun pa_context_get_source_output_info(
        c: Pointer,
        idx: Int,
        cb: SourceOutputInfoCallback,
        userdata: Pointer?,
    ): Pointer?

    fun pa_context_move_source_output_by_name(
        c: Pointer,
        idx: Int,
        source: String,
        cb: Pointer?,
        userdata: Pointer?,
    ): Pointer?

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

internal fun interface SourceOutputInfoCallback : Callback {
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

/** `pa_source_output_info` up to the fields we read (introspect.h); later fields are never touched. */
@Structure.FieldOrder(
    "index", "name", "ownerModule", "client", "source", "sampleSpec", "channelMap",
    "bufferUsec", "sourceUsec", "resampleMethod", "driver", "proplist",
)
internal class SourceOutputInfo(pointer: Pointer) : Structure(pointer) {
    @JvmField
    var index: Int = 0
    @JvmField
    var name: Pointer? = null
    @JvmField
    var ownerModule: Int = 0
    @JvmField
    var client: Int = 0
    @JvmField
    var source: Int = 0
    @JvmField
    var sampleSpec: SampleSpec = SampleSpec()
    @JvmField
    var channelMap: ChannelMap = ChannelMap()
    @JvmField
    var bufferUsec: Long = 0
    @JvmField
    var sourceUsec: Long = 0
    @JvmField
    var resampleMethod: Pointer? = null
    @JvmField
    var driver: Pointer? = null
    @JvmField
    var proplist: Pointer? = null
}

private const val PA_CHANNELS_MAX = 32
internal const val PA_SAMPLE_S16LE = 3
internal const val PA_INVALID_INDEX = -1
internal const val PA_CONTEXT_READY = 4

// PA_CONTEXT_FAILED and PA_CONTEXT_TERMINATED.
internal val PA_CONTEXT_GONE = 5..6
internal const val PA_OPERATION_RUNNING = 0
internal const val PA_STREAM_DONT_MOVE = 0x0200
internal const val PA_STREAM_ADJUST_LATENCY = 0x2000
internal const val PA_SUBSCRIPTION_MASK_SINK_INPUT = 0x0004
internal const val PA_SUBSCRIPTION_MASK_SOURCE_OUTPUT = 0x0008
internal const val PA_SUBSCRIPTION_EVENT_SINK_INPUT = 0x0002
internal const val PA_SUBSCRIPTION_EVENT_SOURCE_OUTPUT = 0x0003
internal const val PA_SUBSCRIPTION_EVENT_FACILITY_MASK = 0x000F
internal const val PA_SUBSCRIPTION_EVENT_REMOVE = 0x0020
internal const val PA_SUBSCRIPTION_EVENT_TYPE_MASK = 0x0030
