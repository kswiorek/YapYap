package org.yapyap.wiring

import org.yapyap.orchestrator.hosting.HostedServicesStore
import org.yapyap.routing.push.port.PushGatewayCredentialsProvider
import org.yapyap.transport.push.FcmServiceAccount

/** The push sender's account, from the services this device's owner set up; the store takes no key that doesn't parse. */
internal class HostedPushGatewayCredentials(private val store: HostedServicesStore) : PushGatewayCredentialsProvider {
    override suspend fun fcmServiceAccount(): FcmServiceAccount? =
        store.services.value?.pushGateway?.let { FcmServiceAccount.parse(it.serviceAccountJson) }
}
