package org.yapyap.orchestrator.runtime.push

import org.yapyap.protocol.AccountId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.FcmClientConfig
import org.yapyap.routing.router.PushGatewayFailure
import kotlin.time.Instant

// The push runtime's vocabulary (docs/mobile/push-notifications.md §2).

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

/** Where this device is woken, from its committed push target. It never shows the token or the endpoint's path. */
public sealed interface LocalPushTargetView {
    public data object None : LocalPushTargetView

    /** Woken through any device that offers the Firebase project [projectId]. */
    public data class Fcm(val projectId: String) : LocalPushTargetView

    /** [endpointHost] is the distributor's host, such as `ntfy.sh`; the path that addresses the device stays hidden. */
    public data class UnifiedPush(val endpointHost: String) : LocalPushTargetView
}

/** Whether this device runs a push gateway, from its committed services, and what it has forwarded since start. */
public sealed interface LocalPushGatewayStatus {
    public data object Disabled : LocalPushGatewayStatus

    /**
     * @property fcmProjectId the Firebase project it pushes to phones of.
     * @property lastFailure the latest send that wasn't accepted since the node started, and [lastFailureAt] when.
     */
    public data class Active(
        val fcmProjectId: String,
        val wakesForwarded: Long,
        val lastFailure: PushGatewayFailure?,
        val lastFailureAt: Instant?,
    ) : LocalPushGatewayStatus
}
