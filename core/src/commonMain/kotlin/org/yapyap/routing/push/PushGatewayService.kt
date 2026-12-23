package org.yapyap.routing.push

import org.yapyap.protocol.PeerId
import kotlin.time.Instant

/**
 * This device as a push provider (docs/mobile/push-notifications.md §1.4): pushes to a phone through FCM or its
 * UnifiedPush endpoint. Where a phone is pushed to comes from the chain and never from who asks, so members can only
 * wake phones that want to be woken.
 */
internal interface PushGatewayService {
    /** Whether this device can push to [phone]: it offers the phone's Firebase project, or forwards UnifiedPush. */
    suspend fun serves(phone: PeerId): Boolean

    /**
     * Pushes to [phone] because [source] asked, and answers once the push service did. A phone pushed to within
     * `RouterConfig.pushGatewayCoalesce` is [WakeAnswer.ACCEPTED] without another push. Nobody waits for the answer
     * after [until], so a request still in line then is [WakeAnswer.UNAVAILABLE] and pushes nothing.
     */
    suspend fun forward(source: PeerId, phone: PeerId, until: Instant): WakeAnswer
}
