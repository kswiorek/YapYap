package org.yapyap

import kotlinx.serialization.Serializable
import org.unifiedpush.android.connector.FailedReason
import org.yapyap.orchestrator.runtime.globalevent.GlobalEventRefusal
import org.yapyap.protocol.envelopes.FcmClientConfig

// The Android push vocabulary (docs/modules/mobile/push-notifications.md §2).

/** What [BackgroundRunner.onPushWake] did with a wake, for the delivering service's log. */
enum class PushWakeHandling {
    /** The app is on screen with its node running, so nothing waits for a sync. */
    IGNORED,

    /** A wake's run is going already; its timer starts again. */
    EXTENDED,

    /** An expedited [PushWakeWorker] was asked for. */
    SCHEDULED,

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
@Serializable
class UnifiedPushEndpoint(
    val url: String,
    @Serializable(with = Base64UrlSerializer::class) val p256dh: ByteArray,
    @Serializable(with = Base64UrlSerializer::class) val auth: ByteArray,
) {
    override fun equals(other: Any?): Boolean =
        other is UnifiedPushEndpoint && other.url == url && other.p256dh.contentEquals(p256dh) &&
            other.auth.contentEquals(auth)

    override fun hashCode(): Int = url.hashCode()

    override fun toString(): String = "UnifiedPushEndpoint"
}

/**
 * The registration asked of a UnifiedPush [distributor] (a package name), and its answer: an [endpoint], a [failure],
 * or neither while it is pending.
 */
@Serializable
data class UnifiedPushRegistration(
    val distributor: String,
    val endpoint: UnifiedPushEndpoint? = null,
    val failure: FailedReason? = null,
)

/**
 * What this app registered for push, kept across process starts ([PushRegistrationFile]).
 *
 * @property fcmConfig the Firebase project the app registers under; the next process start initializes Firebase for
 *   it, before a push can arrive.
 * @property declinedDistributor a distributor that unregistered this app (from its own screens); it is not chosen
 *   again until the user picks it.
 */
@Serializable
data class PushRegistration(
    @Serializable(with = FcmClientConfigSerializer::class) val fcmConfig: FcmClientConfig? = null,
    val unifiedPush: UnifiedPushRegistration? = null,
    val declinedDistributor: String? = null,
)

/** Where this device's push wakes stand, for the settings screen. */
sealed interface AndroidPushStatus {
    /** The Firebase project this device is woken through, when it is by FCM. */
    val inUseProjectId: String?
        get() = (this as? Fcm)?.projectId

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

    /** Woken through FCM, by any device that offers the Firebase project [projectId]. */
    data class Fcm(val projectId: String) : AndroidPushStatus

    /** Woken through [distributor]. */
    data class UnifiedPush(val distributor: String) : AndroidPushStatus

    /** Registered with [distributor], which hasn't answered yet. */
    data class WaitingForDistributor(val distributor: String) : AndroidPushStatus

    /**
     * The Firebase project [projectId] is another than this process initialized, and Firebase switches projects only at
     * a process start. The project is saved, and the next start registers under it; until then the published target
     * stays as it was.
     */
    data class RestartRequired(val projectId: String) : AndroidPushStatus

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
