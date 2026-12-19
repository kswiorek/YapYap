package org.yapyap.routing.push.port

/**
 * The push gateway's secrets as this device's keyring holds them: `KeySlot.PushGatewayFcmServiceAccount` and
 * `KeySlot.PushGatewayVapidPrivate` (docs/mobile/push-notifications.md, Settled Decision 2). Routing can't reach the
 * keyring, so the composition root implements this port. Every call reads the keyring; the gateway keeps what it
 * parsed.
 */
internal interface PushGatewayCredentialsProvider {
    /** The Firebase service-account key file, JSON as UTF-8 bytes; null when none is stored or the keyring can't answer. */
    suspend fun fcmServiceAccountJson(): ByteArray?

    /** The VAPID private key, PKCS#8 DER; null when none is stored or the keyring can't answer. */
    suspend fun vapidPrivateKey(): ByteArray?
}
