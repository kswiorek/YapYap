package org.yapyap.routing.outbound

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.protocol.PacketType
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.SignalHeader
import org.yapyap.protocol.envelopes.WebRtcSignal
import org.yapyap.routing.router.RouterTransport
import org.yapyap.routing.router.RoutingContext
import org.yapyap.transport.webrtc.types.OutgoingWebRtcSignal
import kotlin.coroutines.cancellation.CancellationException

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
    /**
     * Subscribes to the transport's outbound signals; the router never hand-pumps them. Each peer's leave in order, in
     * a coroutine of its own, so that a Tor dial to one that is gone holds up no other peer's.
     */
    fun runIn(scope: CoroutineScope): Job = scope.launch {
        val peers = HashMap<PeerId, Channel<OutgoingWebRtcSignal>>()
        ctx.webRtcTransport.outgoingSignals.collect { outgoing ->
            peers.getOrPut(outgoing.signal.target) {
                Channel<OutgoingWebRtcSignal>(Channel.UNLIMITED).also { signals ->
                    launch { for (signal in signals) sendIfCurrent(signal) }
                }
            }.trySend(outgoing)
        }
    }

    private suspend fun sendIfCurrent(outgoing: OutgoingWebRtcSignal) {
        val signal = outgoing.signal
        try {
            // Signals wait their turn behind the peer's slower ones (a Tor dial runs up to its budget). One whose
            // session has ended meanwhile would only disturb the peer's current session: a late first offer
            // would even make a polite peer roll its own live offer back.
            if (!stillCurrent(signal)) return
            // Sealed only once it can leave: the peer's ratchet has to step over every signal that was sealed and
            // never arrived, and it steps over only so many (docs/modules/e2ee.md).
            if (!goesOverSession(signal, outgoing.overSession)) {
                dispatcher.connectTor(signal.target)
                if (!stillCurrent(signal)) return
            }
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

    private fun stillCurrent(signal: WebRtcSignal): Boolean {
        if (ctx.webRtcTransport.isCurrent(signal)) return true
        AppLog.debug(
            component = LogComponent.ROUTER,
            event = LogEvent.OUTBOX_DISPATCH_FAILED,
            message = "WebRTC signal not sent: its session has ended",
            fields = mapOf("kind" to signal.kind, "target" to signal.target, "session" to signal.sourceSession),
        )
        return false
    }

    private fun goesOverSession(signal: WebRtcSignal, overSession: Boolean): Boolean =
        overSession && ctx.webRtcTransport.hasSession(signal.target)

    suspend fun signal(signal: WebRtcSignal, overSession: Boolean) {
        val envelope = ctx.envelope(
            packetType = PacketType.SIGNAL,
            target = signal.target,
            routingHeader = SignalHeader.of(signal).encode(),
            content = ctx.envelopeProtections.signal.seal(signal),
            expiresAt = ctx.clock.now() + ctx.routerConfig.value.signalLifetime,
            dispositionRequested = false,
        )
        if (goesOverSession(signal, overSession)) {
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
}
