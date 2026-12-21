package org.yapyap

import android.util.Log
import org.unifiedpush.android.connector.FailedReason
import org.unifiedpush.android.connector.PushService
import org.unifiedpush.android.connector.data.PushEndpoint
import org.unifiedpush.android.connector.data.PushMessage
import org.yapyap.gui.session.runGuarded
import kotlin.io.encoding.Base64

private const val TAG = "YapYapPush"

/**
 * Receives what a UnifiedPush distributor sends: the connector's own exported receiver takes the distributor's
 * broadcast and binds this service to hand it over, on the main thread. Endpoints and refusals go to
 * [AndroidPushManager], which publishes the target; a message is a push wake, decrypted by the connector already.
 */
class YapUnifiedPushService : PushService() {
    private val app get() = application as YapYapApplication

    override fun onNewEndpoint(endpoint: PushEndpoint, instance: String) {
        val keys = endpoint.pubKeySet
        val decoded = keys?.let {
            runGuarded { UnifiedPushEndpoint(endpoint.url, base64Url.decode(it.pubKey), base64Url.decode(it.auth)) }
                .getOrNull()
        }
        if (decoded == null) {
            // Without its keys the endpoint can't be encrypted to, so it is no use to the senders.
            Log.w(TAG, "The UnifiedPush distributor gave an endpoint without usable WebPush keys")
            app.push.onUnifiedPushFailed(UnifiedPushFailure.INTERNAL_ERROR)
        } else {
            app.push.onUnifiedPushEndpoint(decoded)
        }
    }

    /**
     * Only a message encrypted to this device's keys is a wake: those are published to the network's members alone,
     * while the endpoint's address alone lets its server, or anyone it leaked to, post a message the connector can't
     * decrypt.
     */
    override fun onMessage(message: PushMessage, instance: String) {
        if (!message.decrypted) {
            Log.w(TAG, "Dropped a UnifiedPush message that was not encrypted to this device")
            return
        }
        val urgency = PushWakeUrgency.fromMarker(message.content)
        val handling = app.background.onPushWake()
        Log.i(TAG, "Push wake through UnifiedPush for a $urgency: $handling")
    }

    override fun onRegistrationFailed(reason: FailedReason, instance: String) {
        Log.w(TAG, "The UnifiedPush distributor refused the registration: $reason")
        app.push.onUnifiedPushFailed(
            when (reason) {
                FailedReason.INTERNAL_ERROR -> UnifiedPushFailure.INTERNAL_ERROR
                FailedReason.NETWORK -> UnifiedPushFailure.NETWORK
                FailedReason.ACTION_REQUIRED -> UnifiedPushFailure.ACTION_REQUIRED
                FailedReason.VAPID_REQUIRED -> UnifiedPushFailure.VAPID_REQUIRED
            },
        )
    }

    override fun onUnregistered(instance: String) {
        app.push.onUnifiedPushUnregistered()
    }

    private companion object {
        /** The connector's keys are unpadded base64url (87 and 22 characters). */
        val base64Url = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT_OPTIONAL)
    }
}
