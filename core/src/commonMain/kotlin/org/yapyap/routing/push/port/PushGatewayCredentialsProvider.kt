package org.yapyap.routing.push.port

import org.yapyap.transport.push.FcmServiceAccount

/**
 * The push provider's secret, which this device's owner set up. Routing knows nothing of the services file, so the
 * composition root implements this port.
 */
internal interface PushGatewayCredentialsProvider {
    /**
     * The Firebase service account as it is now; null when this device has none, or its owner's file has not been read
     * since start.
     */
    suspend fun fcmServiceAccount(): FcmServiceAccount?
}
