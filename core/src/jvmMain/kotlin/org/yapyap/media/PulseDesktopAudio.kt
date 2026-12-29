package org.yapyap.media

import com.sun.jna.Pointer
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
                else -> connection.release(pa.pa_context_get_sink_input_info(connection.context, index, onInfo, null))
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
                connection.subscribe(PA_SUBSCRIPTION_MASK_SINK_INPUT, onEvent)
                connection.release(pa.pa_context_get_sink_input_info_list(connection.context, onInfo, null))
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
            // Bound to its sink input: moved by the desktop's mixer, or left without the input, it would record the
            // microphone instead.
            val flags = PA_STREAM_ADJUST_LATENCY or PA_STREAM_DONT_MOVE
            if (pa.pa_stream_connect_record(stream, null, attr, flags) < 0) {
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
