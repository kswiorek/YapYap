package org.yapyap

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.yapyap.gui.session.runGuarded
import org.yapyap.orchestrator.runtime.globalevent.GlobalEventRefusal
import org.yapyap.orchestrator.runtime.push.FcmGatewayPublicConfig
import org.yapyap.protocol.PeerId

// The Android push vocabulary (docs/mobile/push-notifications.md, P6).

/** What a push wake is for, from the Stage 1 marker the gateway or sender put in it. */
enum class PushWakeUrgency {
    MESSAGE,
    CALL;

    companion object {
        /**
         * The urgency the marker names: `{"v":"1","u":"c"}` is a call's. Every other wake is a message's, a newer
         * marker version's too, since a wake of any kind means there is something to sync.
         */
        fun fromMarker(data: Map<String, String>): PushWakeUrgency = if (data["u"] == "c") CALL else MESSAGE

        /** [fromMarker] for a WebPush body, the marker as JSON; a body that isn't one is a message's wake. */
        fun fromMarker(body: ByteArray): PushWakeUrgency {
            val root = runGuarded { Json.parseToJsonElement(body.decodeToString()) }.getOrNull() as? JsonObject
            val data = root.orEmpty().mapNotNull { (key, value) ->
                (value as? JsonPrimitive)?.takeIf { it.isString }?.let { key to it.content }
            }.toMap()
            return fromMarker(data)
        }
    }
}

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

/** Why a UnifiedPush distributor refused a registration; the connector's `FailedReason`. */
enum class UnifiedPushFailure {
    INTERNAL_ERROR,
    NETWORK,

    /** The distributor needs the user (logged out of its server, say); registering again fails until then. */
    ACTION_REQUIRED,

    /** The distributor takes only VAPID registrations; one through a gateway's VAPID key is tried next. */
    VAPID_REQUIRED,
}

/**
 * The registration asked of a UnifiedPush [distributor] (a package name), with the VAPID key of the gateway it goes
 * through, if any, and the distributor's answer: an [endpoint], a [failure], or neither while it is pending.
 */
data class UnifiedPushRegistration(
    val distributor: String,
    val vapidPublicKey: String?,
    val endpoint: UnifiedPushEndpoint? = null,
    val failure: UnifiedPushFailure? = null,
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
    val fcmConfig: FcmGatewayPublicConfig? = null,
    val unifiedPush: UnifiedPushRegistration? = null,
    val declinedDistributor: String? = null,
)

/** Where this device's push wakes stand, for the settings screen. */
sealed interface AndroidPushStatus {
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

    data class DistributorRefused(val distributor: String, val failure: UnifiedPushFailure) : AndroidPushStatus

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
