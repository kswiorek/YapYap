package org.yapyap.transport.tor.backend

import io.ktor.network.sockets.*
import io.ktor.utils.io.*
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.protocol.TorEndpoint
import org.yapyap.transport.tor.TorIncomingFrame
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration

/**
 * One open, bidirectional connection through Tor (or loopback): the raw byte channels of a
 * stream whose hello has already been exchanged. The backend only dials and accepts; the
 * record protocol on top ([TorStreamRecordType]) belongs to the transport.
 */
internal interface TorDuplex {
    val input: ByteReadChannel
    val output: ByteWriteChannel

    /** Idempotent; unblocks pending reads and writes. */
    fun close()
}

/** An accepted stream: [source] is the endpoint the dialer *claims* in its hello (unauthenticated). */
internal class TorInboundStream(
    val source: TorEndpoint,
    val duplex: TorDuplex,
)

/** [TorDuplex] over a ktor socket whose read channel may already be open (a socket hands it out once). */
internal class SocketTorDuplex(
    private val socket: Socket,
    override val input: ByteReadChannel = socket.openReadChannel(),
    override val output: ByteWriteChannel = socket.openWriteChannel(autoFlush = false),
) : TorDuplex {
    override fun close() {
        runCatching { socket.close() }
    }
}

/**
 * Accepts connections on [listener] and passes each to [onClient] until the listener is closed. A failed accept (too
 * many open files, a connection gone before it was taken) ends nothing: without this loop no peer reaches the device
 * until the app starts again. It goes on after [retryDelay], since the cause may last.
 */
internal suspend fun acceptConnections(listener: ServerSocket, retryDelay: Duration, onClient: (Socket) -> Unit) {
    while (true) {
        val client = try {
            listener.accept()
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            return // The listener's own cancellation: it was closed.
        } catch (e: Exception) {
            if (listener.isClosed) return
            AppLog.warn(
                component = LogComponent.TOR_BACKEND,
                event = LogEvent.SESSION_FAILED,
                message = "Accepting a connection failed; going on",
                fields = mapOf("error" to e.toString()),
            )
            delay(retryDelay)
            continue
        }
        onClient(client)
    }
}

/**
 * Accept-side handling shared by every socket backend: reads the connection's first int and
 * either hands the open stream to [streams] (session), answers our own reachability probe
 * (echoes its nonce), or reads one frame from an older build and emits it to [frames]. Closes
 * the socket unless a stream was handed off. A connection that is malformed or breaks off is
 * logged and closed, never thrown: any peer or network change can cause one, and nothing above
 * catches it. Cancellation is rethrown, so stopping the backend stays an ordinary stop.
 * Returns whether a stream was handed off.
 */
internal suspend fun handleTorConnection(
    client: Socket,
    maxPayloadBytes: Int,
    frames: MutableSharedFlow<TorIncomingFrame>,
    streams: SendChannel<TorInboundStream>,
    backendName: String,
): Boolean {
    var handedOff = false
    try {
        val input = client.openReadChannel()
        when (val magic = input.readInt()) {
            TOR_STREAM_MAGIC -> {
                val stream = TorInboundStream(readTorStreamHelloBody(input), SocketTorDuplex(client, input))
                handedOff = streams.trySend(stream).isSuccess
                if (!handedOff) {
                    AppLog.warn(
                        component = LogComponent.TOR_BACKEND,
                        event = LogEvent.SESSION_FAILED,
                        message = "Inbound $backendName stream dropped: nobody is taking streams",
                        fields = mapOf("source" to stream.source.onionAddress),
                    )
                }
            }

            TOR_PROBE_MAGIC -> {
                val nonce = input.readExact(TOR_PROBE_NONCE_SIZE)
                val output = client.openWriteChannel(autoFlush = false)
                output.writeFully(nonce)
                output.flush()
            }

            TOR_TRANSPORT_FRAME_MAGIC -> frames.emit(readTorTransportFrameBody(input, maxPayloadBytes))
            else -> throw IllegalArgumentException("Invalid Tor transport magic 0x${magic.toUInt().toString(16)}")
        }
    } catch (e: CancellationException) {
        throw e
    } catch (error: Exception) {
        AppLog.warn(
            component = LogComponent.TOR_BACKEND,
            event = LogEvent.ENVELOPE_DECODE_FAILED,
            message = "Inbound $backendName connection failed; closing it",
            fields = mapOf("error" to error.toString()),
        )
    } finally {
        if (!handedOff) runCatching { client.close() }
    }
    return handedOff
}
