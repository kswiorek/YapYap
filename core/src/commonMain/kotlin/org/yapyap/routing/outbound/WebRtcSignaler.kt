package org.yapyap.routing.outbound

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.protocol.PacketType
import org.yapyap.protocol.envelopes.SignalHeader
import org.yapyap.protocol.envelopes.WebRtcSignal
import org.yapyap.routing.router.RouterTransport
import org.yapyap.routing.router.RoutingContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.seconds

/**
 * The SIGNAL family's outbound half: a WebRTC signaling message from our transport to a peer's,
 * sealed and dispatched over that session's own envelope channel when it can carry it
 * (renegotiation of a live session), over Tor otherwise (a new session, an ICE restart, a failed
 * direct send). Purely a transport-to-transport pass-through — no outbox row, no account, no
 * retry — one half of the pair with [org.yapyap.routing.inbound.SignalInboundHandler].
 */
internal class WebRtcSignaler(
    private val ctx: RoutingContext,
    private val dispatcher: EnvelopeDispatcher,
) {
    /** Subscribes to the transport's outbound signals; the router never hand-pumps them. */
    fun runIn(scope: CoroutineScope): Job = scope.launch {
        ctx.webRtcTransport.outgoingSignals.collect { outgoing ->
            val signal = outgoing.signal
            // Signals wait their turn here behind slower ones (a Tor dial runs up to its budget). One whose
            // session has ended meanwhile would only disturb the peer's current session: a late first offer
            // would even make a polite peer roll its own live offer back.
            if (!ctx.webRtcTransport.isCurrent(signal)) {
                AppLog.debug(
                    component = LogComponent.ROUTER,
                    event = LogEvent.OUTBOX_DISPATCH_FAILED,
                    message = "WebRTC signal not sent: its session has ended",
                    fields = mapOf("kind" to signal.kind, "target" to signal.target, "session" to signal.sourceSession),
                )
                return@collect
            }
            try {
                signal(signal, outgoing.overSession)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Ephemeral by design: the session attempt fails and the opener retries.
                AppLog.debug(
                    component = LogComponent.ROUTER,
                    event = LogEvent.OUTBOX_DISPATCH_FAILED,
                    message = "WebRTC signal not sent",
                    fields = mapOf("target" to signal.target, "error" to e.toString()),
                )
            }
        }
    }

    suspend fun signal(signal: WebRtcSignal, overSession: Boolean) {
        val envelope = ctx.envelope(
            packetType = PacketType.SIGNAL,
            target = signal.target,
            routingHeader = SignalHeader.of(signal).encode(),
            content = ctx.envelopeProtections.signal.seal(signal),
            expiresAt = ctx.clock.now() + SIGNAL_LIFETIME,
            dispositionRequested = false,
        )
        if (overSession && ctx.webRtcTransport.hasSession(signal.target)) {
            try {
                dispatcher.dispatch(envelope = envelope, transport = RouterTransport.WEBRTC)
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.debug(
                    component = LogComponent.ROUTER,
                    event = LogEvent.OUTBOX_DISPATCH_FAILED,
                    message = "WebRTC signal not sent on its session; falling back to Tor",
                    fields = mapOf("target" to signal.target, "error" to e.toString()),
                )
            }
        }
        dispatcher.dispatch(envelope = envelope, transport = RouterTransport.TOR)
    }

    private companion object {
        val SIGNAL_LIFETIME = 600.seconds
    }
}
