package org.yapyap.routing.link

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.yapyap.protocol.PeerId
import org.yapyap.routing.router.RoutingContext
import kotlin.time.Duration
import kotlin.time.Instant

/**
 * What other devices said last of themselves, as a [LinkedStateTeller] tells it. A device's word holds while it has a
 * link; once its last one closed, it changes by the [fades], so that a short interruption changes nothing.
 */
internal class LinkedStates<T : Any>(
    private val ctx: RoutingContext,
    /** What becomes of a device's word after its last link closed, in order of time; the last one forgets it. */
    private val fades: () -> List<Fade<T>>,
    /** Every device's word, after each change; called under a lock, so in order. */
    private val onChange: (Map<PeerId, T>) -> Unit,
) {
    /** The state a device is left with [after] its last link closed; null forgets it. */
    class Fade<T : Any>(val after: Duration, val leaves: (T) -> T?)

    /** [sentAt] is by the sender's clock, [heardAt] by this device's. */
    private class Heard<T>(val state: T, val sentAt: Instant, val heardAt: Instant)

    private class Departure(val device: PeerId)

    /** Changed under [lock]. */
    private val heard = HashMap<PeerId, Heard<T>>()
    private val lock = Mutex()

    /** The devices without a link whose word still holds, each with its latest departure. Under [lock]. */
    private val departed = HashMap<PeerId, Departure>()

    /** Every departure, to be followed up when its time has passed. */
    private val departures = Channel<Departure>(Channel.UNLIMITED)

    fun runIn(scope: CoroutineScope): List<Job> = listOf(
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            ctx.peerLinks.linkUps.collect { up -> lock.withLock { followLinks(up.peer) } }
        },
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            ctx.peerLinks.linkDowns.collect { peer -> lock.withLock { followLinks(peer) } }
        },
        scope.launch { for (departure in departures) launch { fade(departure) } },
    )

    /**
     * [device] said something at [sentAt], by its own clock: its state is now what [next] makes of the last one. Null
     * says nothing, and so does what a later word has overtaken.
     */
    suspend fun hear(device: PeerId, sentAt: Instant, next: (last: T?) -> T?) = lock.withLock {
        val now = ctx.clock.now()
        val last = heard[device]
        if (last != null && isOvertaken(last, sentAt, now)) return@withLock
        heard[device] = Heard(next(last?.state) ?: return@withLock, sentAt, now)
        // It may be handled only after the link it came over closed.
        followLinks(device)
        changed()
    }

    /** Takes what [next] makes of the last word of [device] for its word, though it didn't say so. Null, or no link, changes nothing. */
    suspend fun assume(device: PeerId, next: (last: T?) -> T?) = lock.withLock {
        if (ctx.peerLinks.linksOf(device).isEmpty()) return@withLock
        val state = next(heard[device]?.state) ?: return@withLock
        // Whatever it says itself, however its clock goes, comes after this.
        heard[device] = Heard(state, Instant.DISTANT_PAST, ctx.clock.now())
        changed()
    }

    /**
     * Tor and WebRTC deliver side by side, so an older packet may come soon after a newer one. Later than that it is the
     * sender's clock that went back.
     */
    private fun isOvertaken(last: Heard<T>, sentAt: Instant, now: Instant): Boolean =
        sentAt < last.sentAt && now - last.heardAt < ctx.routerConfig.value.deviceStateReorderSpan

    /** Has the word of [device] fade if it has no link, unless it is linked again; a later departure counts anew. Under [lock]. */
    private fun followLinks(device: PeerId) {
        if (ctx.peerLinks.linksOf(device).isNotEmpty()) {
            departed -= device
        } else if (device in heard) {
            Departure(device).let {
                departed[device] = it
                departures.trySend(it)
            }
        }
    }

    private suspend fun fade(departure: Departure) {
        val device = departure.device
        var waited = Duration.ZERO
        for (fade in fades()) {
            delay(fade.after - waited)
            waited = fade.after
            lock.withLock {
                val last = heard[device]
                if (last == null || !isGone(departure)) return
                val left = fade.leaves(last.state)
                if (left == null) {
                    heard -= device
                    departed -= device
                } else {
                    heard[device] = Heard(left, last.sentAt, last.heardAt)
                }
                changed()
            }
        }
    }

    /** Whether the device has not been linked again since [departure], nor left once more. Under [lock]. */
    private fun isGone(departure: Departure): Boolean =
        departed[departure.device] === departure && ctx.peerLinks.linksOf(departure.device).isEmpty()

    private fun changed() = onChange(heard.mapValues { it.value.state })
}
