package org.yapyap.routing.push

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.PushWakeUrgency
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant

/**
 * One wake per device and urgency per window, the coalescing both push sides use. A message and a call are separate
 * keys, so a call is never held back by a message's window. One key per device and urgency, and only for devices
 * the caller has checked, so the map stays as small as the network.
 */
internal class WakeCoalescer(private val clock: Clock) {
    private val lock = Mutex()
    private val opened = mutableMapOf<Pair<PeerId, PushWakeUrgency>, Instant>()

    /**
     * True when no wake for [device] and [urgency] was let through within [window]; the window then starts now. A
     * window opened in the future (the clock went back) counts as over.
     */
    suspend fun tryOpen(device: PeerId, urgency: PushWakeUrgency, window: Duration): Boolean = lock.withLock {
        val now = clock.now()
        val last = opened[device to urgency]
        if (last != null && last <= now && now - last < window) return@withLock false
        opened[device to urgency] = now
        true
    }
}
