package org.yapyap

import android.content.Context
import org.unifiedpush.android.connector.UnifiedPush
import org.unifiedpush.android.connector.data.ResolvedDistributor

/**
 * [UnifiedPushBridge] over the UnifiedPush connector (3.x), with its one default instance. The connector keeps the
 * distributor, its token and the WebPush keys, and decrypts each message itself (RFC 8291).
 */
class ConnectorUnifiedPushBridge(private val context: Context) : UnifiedPushBridge {
    override fun distributors(): List<String> = UnifiedPush.getDistributors(context)

    override fun defaultDistributor(): String? =
        (UnifiedPush.resolveDefaultDistributor(context) as? ResolvedDistributor.Found)?.packageName

    override fun register(distributor: String, vapidPublicKey: String?) {
        UnifiedPush.saveDistributor(context, distributor)
        UnifiedPush.register(context, vapid = vapidPublicKey)
    }

    override fun unregister() {
        UnifiedPush.unregister(context)
    }
}
