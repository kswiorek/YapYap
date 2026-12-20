package org.yapyap.orchestrator.push

import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.globalevent.GlobalEventRefusal
import org.yapyap.orchestrator.runtime.push.PushGatewayConfigRefusal

/**
 * Runs this device's push gateway: keeps its keys in the keyring and its entry in this device's services on the chain
 * (docs/mobile/push-notifications.md, Settled Decisions 2–3). The runtime's push service and the headless bootstrap
 * both go through it, one change at a time.
 *
 * Every publish carries this device's whole service list, since the latest one replaces it: the committed services
 * with only the push-gateway entry changed. A refusal leaves the keyring and the chain as they were. An
 * infrastructure failure part way through may leave the keyring ahead of the chain; [reconcile] at the next start
 * withdraws whatever the keyring can't serve.
 */
internal interface PushGatewaySetup {
    /** See `PushService.configureFcmGateway`. */
    suspend fun configureFcm(
        projectId: String,
        applicationId: String,
        apiKey: String,
        gcmSenderId: String,
        serviceAccountJson: String,
    ): Outcome<PushGatewayConfigRefusal>

    /** See `PushService.enableVapidOnlyGateway`. */
    suspend fun enableVapidOnly(): Outcome<PushGatewayConfigRefusal>

    /** See `PushService.disableGateway`. */
    suspend fun disable(): Outcome<GlobalEventRefusal>

    /**
     * Brings this device's committed gateway entry in line with the keyring: a Firebase project whose key is missing
     * or belongs to another project is withdrawn, and the VAPID key published is the one the keyring holds (or none).
     * Changes nothing while the keyring can't answer, or while this device is not confirmed.
     */
    suspend fun reconcile()
}
