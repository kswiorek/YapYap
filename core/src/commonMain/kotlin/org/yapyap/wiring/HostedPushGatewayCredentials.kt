package org.yapyap.wiring

import org.yapyap.orchestrator.hosting.HostedServicesStore
import org.yapyap.routing.push.port.PushGatewayCredentialsProvider

/** The push sender's key, from the services this device's owner set up. */
internal class HostedPushGatewayCredentials(private val store: HostedServicesStore) : PushGatewayCredentialsProvider {
    override fun fcmServiceAccountJson(): String? = store.services.value?.pushGateway?.serviceAccountJson
}
