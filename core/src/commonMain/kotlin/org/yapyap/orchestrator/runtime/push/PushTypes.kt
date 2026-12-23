package org.yapyap.orchestrator.runtime.push

import org.yapyap.orchestrator.runtime.globalevent.GlobalEventRefusal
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

/** Why a gateway configuration was refused. Nothing is written to the keyring or the chain on a refusal. */
public sealed interface PushGatewayConfigRefusal {
    /** This device is not confirmed by the global chain yet, so it can't publish what it offers. */
    public data object NotOnboarded : PushGatewayConfigRefusal

    /** The service-account key file is not one Google issues: not JSON, a field missing, or an unusable key. */
    public data object InvalidServiceAccountJson : PushGatewayConfigRefusal

    /**
     * Google won't let the key push for the project. A key of another project works only once the project's owner gave
     * its service account the "Firebase Cloud Messaging API Admin" role.
     */
    public data object AccessDenied : PushGatewayConfigRefusal

    /** Google couldn't be asked whether the key may push for the project; try again. */
    public data object AccessNotChecked : PushGatewayConfigRefusal

    /** The OS keyring didn't answer (locked or unreachable); try again once it is unlocked. */
    public data object KeyringUnavailable : PushGatewayConfigRefusal

    /** The key was fine, but publishing the gateway to the chain was refused. */
    public data class PublishFailed(val reason: GlobalEventRefusal) : PushGatewayConfigRefusal
}
