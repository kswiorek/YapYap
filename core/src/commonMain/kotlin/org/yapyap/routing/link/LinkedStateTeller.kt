package org.yapyap.routing.link

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.logging.LogLevel
import org.yapyap.logging.guarded
import org.yapyap.protocol.PeerId
import org.yapyap.routing.router.RoutingContext

/**
 * Tells a [state] of this device to some [devices] over their open links: when it changes, and to a device as one of its
 * links comes up or goes while another stays, since what was on its way may be lost. Each telling is the whole state, so
 * one that was missed is made up for by the next; a device without a link gets it once it has one. A null state is
 * nothing to tell.
 *
 * What the state means is its owner's concern; [LinkedStates] is the receiving side.
 */
internal class LinkedStateTeller<T : Any>(
    private val ctx: RoutingContext,
    private val state: StateFlow<T?>,
    /** Whom the state is for, linked or not; read for every telling. */
    private val devices: suspend () -> Collection<PeerId>,
    /** What a failure is logged as. */
    private val event: LogEvent,
    private val send: suspend (device: PeerId, state: T) -> Unit,
) {
    /** The devices to tell the state to; null for all of them. */
    private val due = Channel<PeerId?>(Channel.UNLIMITED)

    /** Tells the devices, until [stop]. */
    private var telling: Job? = null

    fun runIn(scope: CoroutineScope): List<Job> = listOf(
        scope.launch { state.filterNotNull().collect { due.trySend(null) } },
        scope.launch(start = CoroutineStart.UNDISPATCHED) { ctx.peerLinks.linkUps.collect { due.trySend(it.peer) } },
        scope.launch(start = CoroutineStart.UNDISPATCHED) { ctx.peerLinks.linkDowns.collect { due.trySend(it) } },
        scope.launch { tellDevices() }.also { telling = it },
    )

    /**
     * Says nothing more. Called before this device logs off: a link closing after that would have it tell once more
     * what no longer holds.
     */
    fun stop() {
        telling?.cancel()
    }

    /** Passes what is [due] on to one coroutine per device, so that a slow link holds up no other device. */
    private suspend fun tellDevices() = coroutineScope {
        val tellers = HashMap<PeerId, Channel<Unit>>()
        for (peer in due) {
            if (state.value == null) continue
            val told = guarded("Devices to tell a state not read") { devices() } ?: continue
            for (device in told) {
                if (peer != null && peer != device || ctx.peerLinks.linksOf(device).isEmpty()) continue
                tellers.getOrPut(device) {
                    Channel<Unit>(Channel.CONFLATED).also { signals -> launch { tell(device, signals) } }
                }.trySend(Unit)
            }
        }
    }

    private suspend fun tell(device: PeerId, signals: Channel<Unit>) {
        for (signal in signals) {
            // A new state, or a link that came or went, is reason enough to try again at once.
            while (!told(device)) withTimeoutOrNull(ctx.routerConfig.value.deviceStateRetryDelay) { signals.receive() }
        }
    }

    /** False when sending failed. Without a link there is nothing to do: the next one brings the state. */
    private suspend fun told(device: PeerId): Boolean {
        // Read as it is sent, so that no older state goes out after a newer one.
        val now = state.value ?: return true
        if (ctx.peerLinks.linksOf(device).isEmpty()) return true
        return guarded("State of this device not sent", device) { send(device, now) } != null
    }

    private suspend fun <R> guarded(failure: String, device: PeerId? = null, block: suspend () -> R): R? = guarded(
        LogComponent.ROUTER,
        event,
        failure,
        fields = device?.let { mapOf("device" to it) }.orEmpty(),
        level = LogLevel.WARN,
    ) { block() }
}
