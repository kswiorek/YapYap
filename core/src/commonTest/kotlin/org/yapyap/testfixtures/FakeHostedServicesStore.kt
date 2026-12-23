package org.yapyap.testfixtures

import kotlinx.coroutines.flow.MutableStateFlow
import org.yapyap.orchestrator.hosting.HostedServices
import org.yapyap.orchestrator.hosting.HostedServicesStore

/** The services file in memory: null is one that can't be read, which refuses every update. */
internal class FakeHostedServicesStore(initial: HostedServices? = HostedServices()) : HostedServicesStore {
    override val services = MutableStateFlow(initial)

    override suspend fun update(change: (HostedServices) -> HostedServices): Boolean {
        services.value = change(services.value ?: return false)
        return true
    }
}
