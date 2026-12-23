package org.yapyap.routing.router

import kotlinx.coroutines.flow.StateFlow

/** This device's push gateway, as the orchestrator sees it (docs/mobile/push-notifications.md §2). Device-local. */
internal interface LocalPushGateway {
    /** What the gateway has forwarded since the node started. */
    val stats: StateFlow<PushGatewayStats>
}
