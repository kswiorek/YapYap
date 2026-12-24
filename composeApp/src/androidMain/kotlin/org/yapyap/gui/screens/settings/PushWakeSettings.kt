package org.yapyap.gui.screens.settings

import org.yapyap.AndroidPushStatus
import org.yapyap.PushUnavailable
import org.yapyap.gui.prefs.PushPrefs
import org.yapyap.gui.prefs.PushProviderChoice
import org.yapyap.orchestrator.runtime.push.PushGatewayView

/**
 * What the push rows of the Notifications pane show (docs/modules/mobile/push-notifications.md §2), from the user's
 * [PushPrefs], where the [org.yapyap.AndroidPushManager] stands, the gateways the network offers and the distributors
 * installed.
 *
 * @property methods the push methods to choose from; empty when the build has only one. The foss build has only
 *   UnifiedPush, unless an FCM choice saved by the play build must be undone.
 * @property projects the Firebase projects the network offers, when FCM may be in use, else null. Empty when it needs
 *   one and the network has none.
 * @property automaticProject no project the list shows is picked, so the app chooses.
 * @property distributors the installed distributors when UnifiedPush may be in use, else null.
 * @property automaticDistributor no installed distributor is picked, so the app takes the default.
 * @property batteryAdvised whether to offer the battery exemption: UnifiedPush may be in use and the app has none. An
 *   exempt app's expedited jobs aren't held to a quota, and a UnifiedPush wake brings no exemption of its own as a
 *   high-priority FCM message does.
 */
data class PushWakeSettings(
    val status: AndroidPushStatus,
    val method: PushProviderChoice,
    val methods: List<PushProviderChoice>,
    val projects: List<ProjectChoice>?,
    val automaticProject: Boolean,
    val distributors: List<DistributorChoice>?,
    val automaticDistributor: Boolean,
    val batteryAdvised: Boolean,
) {
    companion object {
        fun of(
            prefs: PushPrefs,
            status: AndroidPushStatus,
            gateways: List<PushGatewayView>,
            installed: List<UnifiedPushApp>,
            hasFcm: Boolean,
            batteryExempt: Boolean,
        ): PushWakeSettings {
            val method = prefs.provider
            val unifiedPush = usesUnifiedPush(method, status, hasFcm)
            val fcm = !unifiedPush && method != PushProviderChoice.OFF
            val projects = gateways.groupBy { it.fcm.projectId }
                .map { (projectId, offering) ->
                    ProjectChoice(
                        projectId = projectId,
                        offeredBy = offering.distinctBy { it.ownerAccountId }.map { it.ownerDisplayName },
                        picked = projectId == prefs.preferredProjectId,
                        inUse = projectId == status.inUseProjectId,
                    )
                }
                .sortedBy { it.projectId }
            val inUseDistributor = status.inUseDistributor
            val distributors = installed.map {
                DistributorChoice(
                    app = it,
                    picked = it.packageName == prefs.unifiedPushDistributor,
                    inUse = it.packageName == inUseDistributor,
                )
            }
            return PushWakeSettings(
                status = status,
                method = method,
                methods = if (hasFcm || method == PushProviderChoice.FCM) METHODS else emptyList(),
                projects = projects.takeIf { fcm },
                automaticProject = projects.none { it.picked },
                distributors = distributors.takeIf { unifiedPush },
                automaticDistributor = distributors.none { it.picked },
                batteryAdvised = unifiedPush && !batteryExempt,
            )
        }

        private val METHODS = listOf(PushProviderChoice.AUTO, PushProviderChoice.FCM, PushProviderChoice.UNIFIED_PUSH)

        /**
         * Whether UnifiedPush wakes this phone, or would: chosen, or what Auto falls to, which is always so in the foss
         * build and in the play build when the status says it went that way.
         */
        private fun usesUnifiedPush(method: PushProviderChoice, status: AndroidPushStatus, hasFcm: Boolean): Boolean =
            when (method) {
                PushProviderChoice.UNIFIED_PUSH -> true
                PushProviderChoice.FCM, PushProviderChoice.OFF -> false
                PushProviderChoice.AUTO -> !hasFcm || status.inUseDistributor != null ||
                    status == AndroidPushStatus.Unavailable(PushUnavailable.NO_DISTRIBUTOR)
            }
    }
}
