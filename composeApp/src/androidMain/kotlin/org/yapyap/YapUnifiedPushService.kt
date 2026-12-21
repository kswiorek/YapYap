package org.yapyap

import android.util.Log
import org.unifiedpush.android.connector.FailedReason
import org.unifiedpush.android.connector.PushService
import org.unifiedpush.android.connector.data.PushEndpoint
import org.unifiedpush.android.connector.data.PushMessage
import org.yapyap.gui.session.runGuarded
import org.yapyap.protocol.Base64Url
import org.yapyap.protocol.envelopes.PushWakeUrgency
import org.yapyap.transport.push.PushWakeMarker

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
            runGuarded {
                UnifiedPushEndpoint(
                    endpoint.url,
                    Base64Url.optionalPadding.decode(it.pubKey),
                    Base64Url.optionalPadding.decode(it.auth),
                )
            }.getOrNull()
        }
        if (decoded == null) {
            // Without its keys the endpoint can't be encrypted to, so it is no use to the senders.
            Log.w(TAG, "The UnifiedPush distributor gave an endpoint without usable WebPush keys")
            app.push.onUnifiedPushFailed(FailedReason.INTERNAL_ERROR)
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
        // A wake of unknown shape still means there is something to sync, so it counts as a message.
        val urgency = PushWakeMarker.urgencyOf(message.content) ?: PushWakeUrgency.MESSAGE
        val handling = app.background.onPushWake()
        Log.i(TAG, "Push wake through UnifiedPush for a $urgency: $handling")
    }

    override fun onRegistrationFailed(reason: FailedReason, instance: String) {
        Log.w(TAG, "The UnifiedPush distributor refused the registration: $reason")
        app.push.onUnifiedPushFailed(reason)
    }

    override fun onUnregistered(instance: String) {
        app.push.onUnifiedPushUnregistered()
    }
}
