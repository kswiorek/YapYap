package org.yapyap.orchestrator.push

import org.yapyap.protocol.envelopes.FcmClientConfig

/** The Firebase project a relay's settings make it push for (docs/mobile/push-notifications.md §2.4). */
internal sealed interface PushGatewaySettings {
    /** Nothing is set: the relay pushes for no Firebase project. */
    data object None : PushGatewaySettings

    /** Some of the values are set and some are not, which is a mistake in the settings. */
    data object Incomplete : PushGatewaySettings

    data class Fcm(val config: FcmClientConfig, val serviceAccountJson: String) : PushGatewaySettings {
        /** Leaves out the key, which is a secret. */
        override fun toString(): String = "Fcm(config=$config)"
    }
}
