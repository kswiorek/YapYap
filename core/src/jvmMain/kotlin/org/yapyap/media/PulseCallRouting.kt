package org.yapyap.media

import com.sun.jna.Pointer
import org.yapyap.config.DesktopOs
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.logging.LogLevel
import org.yapyap.logging.guarded

/**
 * Puts libwebrtc's own streams on the chosen devices of a Linux sound server (PulseAudio, and PipeWire through its
 * Pulse layer). Its audio module there cannot tell webrtc-java which device is which, so it opens the system's
 * defaults whatever it is asked for. Each stream of ours it starts is moved once, when it reaches a device, and the
 * running ones when the choice changes: one the user moves in the system's mixer stays where they put it until then.
 */
internal class PulseCallRouting private constructor(private val server: PulseConnection) : AutoCloseable {
    private val pa = server.pa
    private val ownPid = ProcessHandle.current().pid().toString()

    private val playout = Direction("playStream") { index, sink ->
        pa.pa_context_move_sink_input_by_name(server.context, index, sink, null, null)
    }
    private val recording = Direction("recStream") { index, source ->
        pa.pa_context_move_source_output_by_name(server.context, index, source, null, null)
    }

    private val onPlayout = SinkInputInfoCallback { _, pointer, eol, _ ->
        logged {
            if (eol != 0 || pointer == null) return@logged
            val info = SinkInputInfo(pointer).apply { read() }
            playout.place(info.index, info.sink, info.name, info.proplist)
        }
    }

    private val onRecording = SourceOutputInfoCallback { _, pointer, eol, _ ->
        logged {
            if (eol != 0 || pointer == null) return@logged
            val info = SourceOutputInfo(pointer).apply { read() }
            recording.place(info.index, info.source, info.name, info.proplist)
        }
    }

    private val onEvent = SubscribeCallback { _, type, index, _ ->
        logged {
            val removed = type and PA_SUBSCRIPTION_EVENT_TYPE_MASK == PA_SUBSCRIPTION_EVENT_REMOVE
            when (type and PA_SUBSCRIPTION_EVENT_FACILITY_MASK) {
                PA_SUBSCRIPTION_EVENT_SINK_INPUT ->
                    if (removed) playout.placed -= index
                    else server.release(pa.pa_context_get_sink_input_info(server.context, index, onPlayout, null))

                PA_SUBSCRIPTION_EVENT_SOURCE_OUTPUT ->
                    if (removed) recording.placed -= index
                    else server.release(pa.pa_context_get_source_output_info(server.context, index, onRecording, null))
            }
        }
    }

    init {
        server.locked {
            server.subscribe(PA_SUBSCRIPTION_MASK_SINK_INPUT or PA_SUBSCRIPTION_MASK_SOURCE_OUTPUT, onEvent)
        }
    }

    /** Plays calls and their tones on the sink named [sink], now and from here on. */
    fun playOn(sink: String) {
        server.locked {
            playout.choose(sink)
            server.release(pa.pa_context_get_sink_input_info_list(server.context, onPlayout, null))
        }
    }

    /** Records calls from the source named [source], now and from here on. */
    fun recordFrom(source: String) {
        server.locked {
            recording.choose(source)
            server.release(pa.pa_context_get_source_output_info_list(server.context, onRecording, null))
        }
    }

    override fun close() {
        server.close()
    }

    private inline fun logged(block: () -> Unit) {
        guarded(LogComponent.MEDIA, LogEvent.MEDIA_SOURCE_FAILED, "Routing a call's sound failed", level = LogLevel.WARN) {
            block()
        }
    }

    /**
     * One way sound goes, moved with [move]; libwebrtc names its streams of it [stream] (audio_device_pulse_linux.cc).
     * Only on the connection's loop or under its lock.
     */
    private inner class Direction(private val stream: String, private val move: (Int, String) -> Pointer?) {
        private var chosen: String? = null

        /** The streams already moved to [chosen]. */
        val placed = mutableSetOf<Int>()

        fun choose(device: String) {
            chosen = device
            placed.clear()
        }

        /**
         * Moves stream [index] if it is ours, not moved yet, and on a [device]. PipeWire lists a stream before it is,
         * and then puts it where our last one was, which would undo an earlier move.
         */
        fun place(index: Int, device: Int, name: Pointer?, properties: Pointer?) {
            val wanted = chosen ?: return
            if (device == PA_INVALID_INDEX || index in placed || !isOurs(name, properties)) return
            placed += index
            server.release(move(index, wanted))
        }

        /** Not the app's other sounds, nor another YapYap's call. */
        private fun isOurs(name: Pointer?, properties: Pointer?): Boolean =
            name?.getString(0, "UTF-8") == stream &&
                    properties?.let { pa.pa_proplist_gets(it, "application.process.id") }?.getString(0, "UTF-8") == ownPid
    }

    companion object {
        /**
         * The routing this OS needs: Linux only, since the audio module opens the device it is given elsewhere. Null
         * without a sound server too: a call on the system's default devices is better than none.
         */
        fun forThisPlatform(): PulseCallRouting? {
            if (DesktopOs.current != DesktopOs.LINUX) return null
            return try {
                PulseCallRouting(PulseConnection())
            } catch (e: IllegalStateException) {
                logUnavailable(e)
            } catch (e: LinkageError) {
                // No libpulse here.
                logUnavailable(e)
            }
        }

        private fun logUnavailable(error: Throwable): PulseCallRouting? {
            AppLog.warn(
                component = LogComponent.MEDIA,
                event = LogEvent.MEDIA_SOURCE_FAILED,
                message = "No connection to the sound server: calls use the system's default devices",
                fields = mapOf("error" to error.message),
            )
            return null
        }
    }
}
