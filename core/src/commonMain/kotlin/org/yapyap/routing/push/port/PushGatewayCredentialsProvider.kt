package org.yapyap.routing.push.port

/**
 * The push provider's secret, which this device's owner set up. Routing knows nothing of the services file, so the
 * composition root implements this port.
 */
internal interface PushGatewayCredentialsProvider {
    /**
     * The Firebase service-account key file, JSON, as it is now; null when this device has none, or its
     * owner's file has not been read since start.
     */
    fun fcmServiceAccountJson(): String?
}
