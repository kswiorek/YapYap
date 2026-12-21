package org.yapyap

import org.unifiedpush.android.connector.FailedReason
import org.yapyap.orchestrator.runtime.globalevent.GlobalEventRefusal
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.FcmClientConfig
import org.yapyap.protocol.envelopes.PushWakeUrgency
import org.yapyap.transport.push.PushWakeMarker

// The Android push vocabulary (docs/mobile/push-notifications.md, P6).

/**
 * The urgency name for a wake's FCM data, for `:androidApp`'s service: it can't see core types, so it calls the
 * core marker parser through this bridge. A wake of unknown shape counts as a message, since there is something to sync.
 */
fun pushWakeUrgencyName(data: Map<String, String>): String =
    (PushWakeMarker.urgencyOf(data) ?: PushWakeUrgency.MESSAGE).name

/** What [BackgroundRunner.onPushWake] did with a wake, for the delivering service's log. */
enum class PushWakeHandling {
    /** The app is on screen with its node running, so nothing waits for a sync. */
    IGNORED,

    /** A wake window was open already; it now ends a full window after this wake. */
    EXTENDED,

    /** [NodeService] holds the process through a new wake window. */
    SERVICE,

    /** Android refused [NodeService] a start from the background; an expedited [PushWakeWorker] holds the window. */
    WORKER,

    /** The always-on mode: [NodeService] runs the node, as after a reboot. */
    ALWAYS_ON,
}

/** This device's FCM token under the Firebase project its process initialized, or why there is none now. */
sealed interface FcmToken {
    /** A token is a capability and is never printed. */
    data class Issued(val value: String) : FcmToken {
        override fun toString(): String = "Issued"
    }

    /** Play services gave none (offline, or busy); FCM calls `onNewToken` once it has one. */
    data object Failed : FcmToken
}

/**
 * A WebPush endpoint a UnifiedPush distributor gave this device, with the keys its wakes are encrypted to (RFC 8291).
 * The endpoint is a capability and is never printed.
 */
class UnifiedPushEndpoint(val url: String, val p256dh: ByteArray, val auth: ByteArray) {
    override fun equals(other: Any?): Boolean =
        other is UnifiedPushEndpoint && other.url == url && other.p256dh.contentEquals(p256dh) &&
            other.auth.contentEquals(auth)

    override fun hashCode(): Int = url.hashCode()

    override fun toString(): String = "UnifiedPushEndpoint"
}

/**
 * The registration asked of a UnifiedPush [distributor] (a package name), with the VAPID key of the gateway it goes
 * through, if any, and the distributor's answer: an [endpoint], a [failure], or neither while it is pending.
 */
data class UnifiedPushRegistration(
    val distributor: String,
    val vapidPublicKey: String?,
    val endpoint: UnifiedPushEndpoint? = null,
    val failure: FailedReason? = null,
)

/**
 * What this app registered for push, kept across process starts.
 *
 * @property fcmConfig the Firebase project the app registers under; the next process start initializes Firebase for
 *   it, before a push can arrive.
 * @property declinedDistributor a distributor that unregistered this app (from its own screens); it is not chosen
 *   again until the user picks it.
 */
data class PushRegistration(
    val fcmConfig: FcmClientConfig? = null,
    val unifiedPush: UnifiedPushRegistration? = null,
    val declinedDistributor: String? = null,
)

/** Where this device's push wakes stand, for the settings screen. */
sealed interface AndroidPushStatus {
    /** The gateway currently waking this device, when the status names one in use. */
    val inUseGatewayDeviceId: PeerId?
        get() = when (this) {
            is Fcm -> gatewayDeviceId
            is UnifiedPush -> gatewayDeviceId
            else -> null
        }

    /** The UnifiedPush distributor currently used, when the status names one. */
    val inUseDistributor: String?
        get() = when (this) {
            is UnifiedPush -> distributor
            is WaitingForDistributor -> distributor
            is DistributorRefused -> distributor
            else -> null
        }

    /** No node is running, so nothing is registered or published now. */
    data object NotRunning : AndroidPushStatus

    /** The user turned push off: this device is woken by its own sync only. */
    data object Off : AndroidPushStatus

    /** Woken through FCM by [gatewayDeviceId]'s push gateway. */
    data class Fcm(val gatewayDeviceId: PeerId) : AndroidPushStatus

    /** Woken through [distributor], by the senders themselves or by [gatewayDeviceId]'s push gateway. */
    data class UnifiedPush(val distributor: String, val gatewayDeviceId: PeerId?) : AndroidPushStatus

    /** Registered with [distributor], which hasn't answered yet. */
    data class WaitingForDistributor(val distributor: String) : AndroidPushStatus

    /**
     * [gatewayDeviceId]'s gateway is of another Firebase project than this process initialized, and Firebase switches
     * projects only at a process start (P0). The project is saved, and the next start registers under it; until then
     * the published target stays as it was.
     */
    data class RestartRequired(val gatewayDeviceId: PeerId) : AndroidPushStatus

    data class Unavailable(val reason: PushUnavailable) : AndroidPushStatus

    data class DistributorRefused(val distributor: String, val failure: FailedReason) : AndroidPushStatus

    /** The chain refused this device's push target (not confirmed yet, say); the next change tries again. */
    data class PublishRefused(val reason: GlobalEventRefusal) : AndroidPushStatus

    /** FCM gave no token, or a call failed; the next change tries again. */
    data object Failed : AndroidPushStatus
}

enum class PushUnavailable {
    /** FCM was chosen, but this build or device has no Google Play services to deliver it. */
    NO_PLAY_SERVICES,

    /** FCM was chosen, but no device in the network offers an FCM gateway. */
    NO_FCM_GATEWAY,

    /** UnifiedPush is used, but no distributor is installed, or several are and none is picked. */
    NO_DISTRIBUTOR,
}
