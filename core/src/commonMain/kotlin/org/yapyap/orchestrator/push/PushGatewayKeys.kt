package org.yapyap.orchestrator.push

/**
 * The formats of the push gateway's two keys, as the push senders read them (docs/mobile/push-notifications.md, P3).
 * The orchestrator can't import the senders' transport layer, so the composition root implements this port. Nothing
 * here touches the keyring, and nothing returned or thrown quotes a key.
 */
internal interface PushGatewayKeys {
    /** The Firebase project of [serviceAccountJson] when it is a usable service-account key file, else null. */
    suspend fun serviceAccountProjectId(serviceAccountJson: String): String?

    /** A new VAPID private key (P-256), PKCS#8 DER: the form `KeySlot.PushGatewayVapidPrivate` holds. */
    suspend fun newVapidPrivateKey(): ByteArray

    /** The VAPID public key (an uncompressed P-256 point) of [privateKey], or null when it is not a usable key. */
    suspend fun vapidPublicKey(privateKey: ByteArray): ByteArray?
}
