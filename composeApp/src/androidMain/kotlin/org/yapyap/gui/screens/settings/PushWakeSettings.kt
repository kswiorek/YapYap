package org.yapyap.gui.screens.settings

import org.yapyap.AndroidPushStatus
import org.yapyap.PushUnavailable
import org.yapyap.gui.prefs.PushPrefs
import org.yapyap.gui.prefs.PushProviderChoice
import org.yapyap.orchestrator.runtime.push.PushGatewayView
import org.yapyap.protocol.PeerId

/**
 * What the push rows of the Notifications pane show (docs/mobile/push-notifications.md, P8), from the user's
 * [PushPrefs], where the [org.yapyap.AndroidPushManager] stands, the gateways the network offers and the distributors
 * installed.
 *
 * @property methods the push methods to choose from; empty when the build has only one. The foss build has only
 *   UnifiedPush, unless an FCM choice saved by the play build must be undone.
 * @property gateways the gateways the method in use may go through, or null when it goes through none. Empty when FCM
 *   needs one and the network has none; null with UnifiedPush and no VAPID gateway, since there it is optional.
 * @property automaticGateway no gateway the list shows is picked, so the app chooses.
 * @property distributors the installed distributors when UnifiedPush may be in use, else null.
 * @property automaticDistributor no installed distributor is picked, so the app takes the default.
 * @property batteryAdvised whether to offer the battery exemption: UnifiedPush may be in use and the app has none. A
 *   distributor's wake starts the node service only when the distributor raises the app or the app is exempt (P0);
 *   otherwise it waits for an expedited job.
 */
data class PushWakeSettings(
    val status: AndroidPushStatus,
    val method: PushProviderChoice,
    val methods: List<PushProviderChoice>,
    val gateways: List<GatewayChoice>?,
    val automaticGateway: Boolean,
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
            val inUseGateway = gatewayInUse(status)
            val offered = gateways.filter { if (unifiedPush) it.vapidPublicKey != null else it.fcm != null }
                .map { GatewayChoice(it, it.deviceId.id == prefs.preferredGatewayId, it.deviceId == inUseGateway) }
            val inUseDistributor = distributorInUse(status)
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
                gateways = when {
                    fcm -> offered
                    unifiedPush -> offered.takeIf { it.isNotEmpty() }
                    else -> null
                },
                automaticGateway = offered.none { it.picked },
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
                PushProviderChoice.AUTO -> !hasFcm || distributorInUse(status) != null ||
                    status == AndroidPushStatus.Unavailable(PushUnavailable.NO_DISTRIBUTOR)
            }

        private fun gatewayInUse(status: AndroidPushStatus): PeerId? = when (status) {
            is AndroidPushStatus.Fcm -> status.gatewayDeviceId
            is AndroidPushStatus.UnifiedPush -> status.gatewayDeviceId
            AndroidPushStatus.NotRunning, AndroidPushStatus.Off, is AndroidPushStatus.WaitingForDistributor,
            is AndroidPushStatus.RestartRequired, is AndroidPushStatus.Unavailable,
            is AndroidPushStatus.DistributorRefused, is AndroidPushStatus.PublishRefused, AndroidPushStatus.Failed,
            -> null
        }

        private fun distributorInUse(status: AndroidPushStatus): String? = when (status) {
            is AndroidPushStatus.UnifiedPush -> status.distributor
            is AndroidPushStatus.WaitingForDistributor -> status.distributor
            is AndroidPushStatus.DistributorRefused -> status.distributor
            AndroidPushStatus.NotRunning, AndroidPushStatus.Off, is AndroidPushStatus.Fcm,
            is AndroidPushStatus.RestartRequired, is AndroidPushStatus.Unavailable, is AndroidPushStatus.PublishRefused,
            AndroidPushStatus.Failed,
            -> null
        }
    }
}
