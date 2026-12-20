package org.yapyap.routing.router

import kotlinx.coroutines.flow.StateFlow

/**
 * This device's push gateway, as the orchestrator's gateway setup sees it (docs/mobile/push-notifications.md, P5).
 * The gateway reads its keys from the keyring when it first needs them and keeps what it parsed; the setup writes
 * them, so it says when they changed. Device-local.
 */
internal interface LocalPushGateway {
    /** What the gateway has forwarded since the node started. */
    val stats: StateFlow<PushGatewayStats>

    /** The gateway's keys in the keyring were replaced or removed: forget what was parsed and read them again on the next wake. */
    suspend fun reloadCredentials()
}
