package org.yapyap.gui.screens.settings

import org.yapyap.orchestrator.runtime.push.PushGatewayView

// The rows of the push settings on Android (docs/mobile/push-notifications.md, P8).

/** A UnifiedPush distributor installed on this phone, with the name the launcher shows for it. */
data class UnifiedPushApp(val packageName: String, val label: String)

/**
 * A push gateway the user may pick.
 *
 * @property picked the user picked it.
 * @property inUse it wakes this phone now.
 */
data class GatewayChoice(val gateway: PushGatewayView, val picked: Boolean, val inUse: Boolean)

/**
 * A UnifiedPush distributor the user may pick.
 *
 * @property picked the user picked it.
 * @property inUse this phone registered with it, whether or not it has answered.
 */
data class DistributorChoice(val app: UnifiedPushApp, val picked: Boolean, val inUse: Boolean)
