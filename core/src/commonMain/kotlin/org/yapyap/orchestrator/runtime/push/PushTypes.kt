package org.yapyap.orchestrator.runtime.push

import org.yapyap.orchestrator.runtime.globalevent.GlobalEventRefusal
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.PeerId
import org.yapyap.routing.router.PushGatewayFailure
import kotlin.time.Instant

// The push runtime's vocabulary (docs/mobile/push-notifications.md, P5).

/**
 * The public identifiers of a push gateway's Firebase project, which a phone needs to register for FCM under it.
 * Google treats them as public client configuration; the gateway's service-account key never leaves its keyring.
 */
public data class FcmGatewayPublicConfig(
    val projectId: String,
    val applicationId: String,
    val apiKey: String,
    val gcmSenderId: String,
)

/**
 * A push gateway the network offers: a device whose committed services include one.
 *
 * @property fcm the Firebase project it forwards FCM wakes under, or null when it offers only WebPush.
 * @property vapidPublicKey its VAPID public key as unpadded base64url (the form UnifiedPush's `register` takes), or
 *   null when it offers only FCM.
 */
public data class PushGatewayView(
    val deviceId: PeerId,
    val ownerAccountId: AccountId,
    val ownerDisplayName: String,
    val fcm: FcmGatewayPublicConfig?,
    val vapidPublicKey: String?,
)

/** Where this device is woken, from its committed push target. It never shows the token or the endpoint's path. */
public sealed interface LocalPushTargetView {
    public data object None : LocalPushTargetView

    public data class Fcm(val gatewayDeviceId: PeerId) : LocalPushTargetView

    /** [endpointHost] is the distributor's host, such as `ntfy.sh`; the path that addresses the device stays hidden. */
    public data class UnifiedPush(val endpointHost: String, val gatewayDeviceId: PeerId?) : LocalPushTargetView
}

/** Whether this device runs a push gateway, from its committed services, and what it has forwarded since start. */
public sealed interface LocalPushGatewayStatus {
    public data object Disabled : LocalPushGatewayStatus

    /**
     * @property fcmProjectId the Firebase project it forwards FCM wakes under, or null when it offers only WebPush.
     * @property lastFailure the latest send that wasn't accepted since the node started, and [lastFailureAt] when.
     */
    public data class Active(
        val fcmProjectId: String?,
        val hasVapid: Boolean,
        val wakesForwarded: Long,
        val lastFailure: PushGatewayFailure?,
        val lastFailureAt: Instant?,
    ) : LocalPushGatewayStatus
}

/** Why a gateway configuration was refused. Nothing is written to the keyring or the chain on a refusal. */
public sealed interface PushGatewayConfigRefusal {
    /** This device is not confirmed by the global chain yet, so it can't publish what it offers. */
    public data object NotOnboarded : PushGatewayConfigRefusal

    /** One of the four Firebase identifiers is blank or too long. */
    public data object InvalidFcmConfig : PushGatewayConfigRefusal

    /** The service-account key file is not one Google issues: not JSON, a field missing, or an unusable key. */
    public data object InvalidServiceAccountJson : PushGatewayConfigRefusal

    /** The service-account key file belongs to another Firebase project than the identifiers name. */
    public data object ProjectIdMismatch : PushGatewayConfigRefusal

    /** The OS keyring didn't answer (locked or unreachable); try again once it is unlocked. */
    public data object KeyringUnavailable : PushGatewayConfigRefusal

    /** The keys were fine, but publishing the gateway to the chain was refused. */
    public data class PublishFailed(val reason: GlobalEventRefusal) : PushGatewayConfigRefusal
}
