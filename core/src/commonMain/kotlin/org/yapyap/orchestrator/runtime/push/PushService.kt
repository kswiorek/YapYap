package org.yapyap.orchestrator.runtime.push

import kotlinx.coroutines.flow.StateFlow
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.globalevent.GlobalEventRefusal
import org.yapyap.protocol.PeerId

/**
 * Push wakes (docs/mobile/push-notifications.md): the push gateways the network offers, where this device is woken,
 * and this device's own gateway.
 *
 * A device is woken through one gateway it picks, or straight at a UnifiedPush endpoint; it publishes that choice as
 * its push target. Running a gateway means holding a Firebase project's service-account key, a VAPID key or both in
 * this device's keyring, and publishing the public half in this device's services. The keys never leave the keyring.
 *
 * Every mutator checks before it writes and returns a refusal as a value; infrastructure failures throw. A call that
 * would publish what the chain already holds publishes nothing and returns `Published`.
 */
public interface PushService {
    /** Every push gateway an active device offers, by owner and then device. */
    public val gateways: StateFlow<List<PushGatewayView>>

    /** Where this device is woken. */
    public val localTarget: StateFlow<LocalPushTargetView>

    /** This device's own gateway. */
    public val localGatewayStatus: StateFlow<LocalPushGatewayStatus>

    /**
     * Wake this device through FCM, with [token] from the gateway [gatewayDeviceId]'s Firebase project. Refused as
     * `TargetNotFound` when that device is unknown or banned, and `TargetNotEligible` when it offers no FCM gateway.
     *
     * @throws IllegalArgumentException when [token] is blank or longer than a token can be.
     */
    public suspend fun registerFcmTarget(gatewayDeviceId: PeerId, token: String): Outcome<GlobalEventRefusal>

    /**
     * Wake this device through the UnifiedPush endpoint [endpointUrl], encrypted to [p256dhPublicKey] and
     * [authSecret] (RFC 8291). Senders post to it themselves, or through [gatewayDeviceId] when it is set, which must
     * offer a VAPID key (`TargetNotFound` or `TargetNotEligible` otherwise).
     *
     * @throws IllegalArgumentException when the endpoint is not https or too long, or a key has the wrong size.
     */
    public suspend fun registerUnifiedPushTarget(
        endpointUrl: String,
        p256dhPublicKey: ByteArray,
        authSecret: ByteArray,
        gatewayDeviceId: PeerId?,
    ): Outcome<GlobalEventRefusal>

    /** Stop waking this device by push; it still gets its messages by sync. */
    public suspend fun clearPushTarget(): Outcome<GlobalEventRefusal>

    /**
     * Run a push gateway for FCM under the Firebase project the four identifiers name, with its service-account key
     * file [serviceAccountJson], and for WebPush with this device's VAPID key, made now if there is none. The key
     * file goes into the keyring and the identifiers, with the VAPID public key, onto the chain. Calling it again
     * with the same identifiers and a new key file of that project replaces the key without a chain event.
     */
    public suspend fun configureFcmGateway(
        projectId: String,
        applicationId: String,
        apiKey: String,
        gcmSenderId: String,
        serviceAccountJson: String,
    ): Outcome<PushGatewayConfigRefusal>

    /**
     * Run a push gateway for WebPush only, with this device's VAPID key, made now if there is none. A Firebase
     * project this gateway offered is withdrawn, and its key is removed from the keyring.
     */
    public suspend fun enableVapidOnlyGateway(): Outcome<PushGatewayConfigRefusal>

    /**
     * Stop running a push gateway: the entry is withdrawn from this device's services and both keys are removed from
     * the keyring. The devices that chose this gateway are no longer woken through it.
     */
    public suspend fun disableGateway(): Outcome<GlobalEventRefusal>
}
