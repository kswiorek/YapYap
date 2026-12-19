package org.yapyap.wiring

import org.yapyap.crypto.keys.KeySlot
import org.yapyap.crypto.store.KeyStore
import org.yapyap.routing.push.port.PushGatewayCredentialsProvider

/** The push gateway's secrets, read from the OS keyring's two gateway slots. */
internal class DefaultPushGatewayCredentialsProvider(
    private val keyStore: KeyStore,
) : PushGatewayCredentialsProvider {
    override suspend fun fcmServiceAccountJson(): ByteArray? = keyStore.getKey(KeySlot.PushGatewayFcmServiceAccount)

    override suspend fun vapidPrivateKey(): ByteArray? = keyStore.getKey(KeySlot.PushGatewayVapidPrivate)
}
