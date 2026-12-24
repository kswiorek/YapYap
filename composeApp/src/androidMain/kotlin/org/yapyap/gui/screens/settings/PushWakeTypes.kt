package org.yapyap.gui.screens.settings

// The rows of the push settings on Android (docs/modules/mobile/push-notifications.md §2).

/** A UnifiedPush distributor installed on this phone, with the name the launcher shows for it. */
data class UnifiedPushApp(val packageName: String, val label: String)

/**
 * A Firebase project the user may pick.
 *
 * @property offeredBy the owners of the devices that offer it, each once.
 * @property picked the user picked it.
 * @property inUse it wakes this phone now.
 */
data class ProjectChoice(
    val projectId: String,
    val offeredBy: List<String>,
    val picked: Boolean,
    val inUse: Boolean,
)

/**
 * A UnifiedPush distributor the user may pick.
 *
 * @property picked the user picked it.
 * @property inUse this phone registered with it, whether or not it has answered.
 */
data class DistributorChoice(val app: UnifiedPushApp, val picked: Boolean, val inUse: Boolean)
