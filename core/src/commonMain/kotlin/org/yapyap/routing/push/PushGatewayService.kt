package org.yapyap.routing.push

import kotlinx.coroutines.flow.StateFlow
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.SystemPayload

/**
 * This device's push gateway (docs/mobile/push-notifications.md, Settled Decisions 1–3): it forwards a member's
 * [SystemPayload.PushWake] to FCM or to a WebPush endpoint, for a device whose committed push target names this
 * device as its gateway. A sender never supplies the token or endpoint, so the gateway is no open relay: it only
 * wakes devices that chose it, for members of the network.
 */
internal interface PushGatewayService {
    /** What the gateway has forwarded since the node started. */
    val stats: StateFlow<PushGatewayStats>

    /**
     * [source] asks the gateway to wake [wake]'s target. The checks and coalescing run here; a wake they let
     * through is sent in the background, so this never waits for a push service. A wake that can't be forwarded is
     * dropped: push only shortens the wait, and the device still gets its messages by pull sync. Stage 1 sends a
     * wake marker only, so [SystemPayload.PushWake.sealedPayload] is not forwarded.
     */
    suspend fun onPushWake(source: PeerId, wake: SystemPayload.PushWake)
}
