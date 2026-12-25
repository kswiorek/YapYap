package org.yapyap.orchestrator.runtime.push

import org.yapyap.orchestrator.runtime.globalevent.GlobalEventRefusal
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.FcmClientConfig

// The push runtime's vocabulary (docs/modules/mobile/push-notifications.md §2).

/**
 * A device that pushes through FCM for others: its committed services include the Firebase project [fcm]. Several may
 * offer the same project, and any of them can wake a phone registered under it.
 */
public data class PushGatewayView(
    val deviceId: PeerId,
    val ownerAccountId: AccountId,
    val ownerDisplayName: String,
    val fcm: FcmClientConfig,
)

/** Why this device was not registered with an endpoint that alerts its user ([PushService.registerAlertTarget]). */
public sealed interface AlertTargetRefusal {
    /** Not an `https` address, or too long. */
    public data object InvalidEndpoint : AlertTargetRefusal

    /**
     * The endpoint's server refused the trial notification, such as for a device it does not know, or has no public
     * address, where no other device would push to it.
     */
    public data object EndpointRefused : AlertTargetRefusal

    /** The endpoint's server didn't answer or couldn't push; try again. */
    public data object EndpointNotReached : AlertTargetRefusal

    /** The endpoint works, but this device can't publish it now. */
    public data class NotPublished(val reason: GlobalEventRefusal) : AlertTargetRefusal
}

/** Where this device is woken, from its committed push target. It never shows the token or the endpoint's path. */
public sealed interface LocalPushTargetView {
    public data object None : LocalPushTargetView

    /** Woken through any device that offers the Firebase project [projectId]. */
    public data class Fcm(val projectId: String) : LocalPushTargetView

    /** [endpointHost] is the distributor's host, such as `ntfy.sh`; the path that addresses the device stays hidden. */
    public data class UnifiedPush(val endpointHost: String) : LocalPushTargetView

    /** Not woken: the server at [endpointHost] tells the user that messages wait. */
    public data class Alert(val endpointHost: String) : LocalPushTargetView
}
