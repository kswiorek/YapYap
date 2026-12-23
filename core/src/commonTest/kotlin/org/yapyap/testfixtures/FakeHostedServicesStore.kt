package org.yapyap.testfixtures

import kotlinx.coroutines.flow.MutableStateFlow
import org.yapyap.orchestrator.hosting.HostedServices
import org.yapyap.orchestrator.hosting.HostedServicesStore

/** The services file in memory: with [fileReadable] false it refuses every update and keeps its last services. */
internal class FakeHostedServicesStore(initial: HostedServices? = HostedServices()) : HostedServicesStore {
    override val services = MutableStateFlow(initial)

    override val fileReadable = MutableStateFlow(true)

    override suspend fun update(change: (HostedServices) -> HostedServices): Boolean {
        if (!fileReadable.value) return false
        services.value = change(services.value ?: HostedServices())
        return true
    }
}
