package org.yapyap.orchestrator.push

import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.globalevent.GlobalEventRefusal
import org.yapyap.orchestrator.runtime.push.PushGatewayConfigRefusal
import org.yapyap.protocol.envelopes.FcmClientConfig

/**
 * Makes this device a push provider: keeps its service-account key in the keyring and its entry in this device's
 * services on the chain (docs/mobile/push-notifications.md §2.1), one change at a time.
 *
 * A refusal leaves the keyring and the chain as they were. An infrastructure failure part way through may leave the
 * keyring ahead of the chain; at the next start `DeviceServicesPublisher` withdraws an entry the keyring can't serve.
 */
internal interface PushGatewaySetup {
    /** See `PushService.configureFcmGateway`. */
    suspend fun configureFcm(
        config: FcmClientConfig,
        serviceAccountJson: String,
    ): Outcome<PushGatewayConfigRefusal>

    /** See `PushService.disableGateway`. */
    suspend fun disable(): Outcome<GlobalEventRefusal>
}
