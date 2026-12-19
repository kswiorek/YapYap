package org.yapyap.routing.push

import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.PushWakeUrgency

/**
 * The sender side of push (docs/mobile/push-notifications.md): wakes a device that has no open link, so it comes
 * online and fetches what was just sent to it. A wake goes where the device's committed push target says: as a
 * [org.yapyap.protocol.envelopes.SystemPayload.PushWake] to the gateway it names (this device's own gateway
 * included), or, for a UnifiedPush target that names none, straight to its WebPush endpoint.
 */
internal interface PushWakeDispatcher {
    /**
     * Wakes [device] for [urgency], unless it has an open link, has no push target, or was woken for [urgency]
     * within the window (`RouterConfig.pushWakeCoalesce`). Never suspends: the wake is planned and sent in the
     * background, and a failed one is only logged, since the pull path delivers anyway.
     */
    fun wake(device: PeerId, urgency: PushWakeUrgency)
}
