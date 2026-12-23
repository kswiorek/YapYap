package org.yapyap.wiring

import org.yapyap.crypto.keys.KeySlot
import org.yapyap.crypto.store.KeyStore
import org.yapyap.routing.push.port.PushGatewayCredentialsProvider

/** The push provider's service-account key, read from its keyring slot. */
internal class DefaultPushGatewayCredentialsProvider(
    private val keyStore: KeyStore,
) : PushGatewayCredentialsProvider {
    override suspend fun fcmServiceAccountJson(): ByteArray? = keyStore.getKey(KeySlot.PushGatewayFcmServiceAccount)
}
