package org.yapyap.routing.push

import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import kotlin.time.Duration

/**
 * The sender side of push (docs/mobile/push-notifications.md §1): gets phones woken that a message or a ringing call
 * waits for, through whichever provider can reach them, until they show up or there is no point any more.
 *
 * A queued message asks through its outbox row ([org.yapyap.routing.store.PushWakeMark]); this interface is for the
 * rest. No report comes back: a wake only shortens the wait, and the pull path delivers anyway.
 */
internal interface PushWakes {
    /** A call rings on [devices] for [duration]: wakes the phones among them meanwhile, whatever links look open. */
    fun callRinging(devices: Collection<PeerId>, duration: Duration)

    /** This device left the call that rang on [devices]: stops waking them for it. */
    fun callEnded(devices: Collection<PeerId>)

    /** [messageId] waits for [device] without an outbox row, its session not being ready: owes the wake in memory. */
    fun messageDeferred(device: PeerId, messageId: MessageId)

    /** Returns once every wake filed so far was asked of a provider and answered, or has none to ask right now. */
    suspend fun awaitAsked()

    /** [device] confirmed [messageId]; a desktop's confirmation leaves its account's phones asleep. */
    fun messageConfirmed(device: PeerId, messageId: MessageId)
}
