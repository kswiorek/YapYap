package org.yapyap.orchestrator.runtime.hosting

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.yapyap.orchestrator.hosting.HostedPushGateway
import org.yapyap.orchestrator.hosting.HostedServices
import org.yapyap.orchestrator.hosting.HostedServicesStore
import org.yapyap.orchestrator.push.FcmAccess
import org.yapyap.orchestrator.push.PushGatewayKeys
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.protocol.envelopes.DeviceService
import org.yapyap.protocol.envelopes.FcmClientConfig

/** [HostingService] over [store]; what it writes is published by `DeviceServicesPublisher`, as an edit of the file is. */
internal class DefaultHostingService(
    private val store: HostedServicesStore,
    private val keys: PushGatewayKeys,
) : HostingService {

    private val _services = MutableStateFlow<HostedServicesView?>(null)
    override val services: StateFlow<HostedServicesView?> = _services.asStateFlow()

    override val fileReadable: StateFlow<Boolean> get() = store.fileReadable

    fun start(scope: CoroutineScope): Job = scope.launch {
        store.services.collect { hosted -> _services.value = hosted?.let { viewOf(it) } }
    }

    private fun viewOf(hosted: HostedServices) = HostedServicesView(
        iceServer = hosted.iceServer?.let { HostedIceServer(it.urls, it.username, it.credential) },
        pushGateway = hosted.pushGateway?.fcm,
    )

    override suspend fun setIceServer(server: HostedIceServer): Outcome<HostingRefusal> {
        val service = try {
            DeviceService.IceServer(server.urls, server.username, server.credential)
        } catch (_: IllegalArgumentException) {
            null
        }
        if (service?.usable != true) return Outcome.Refused(HostingRefusal.InvalidIceServer)
        return write { it.copy(iceServer = service) }
    }

    override suspend fun removeIceServer(): Outcome<HostingRefusal> = write { it.copy(iceServer = null) }

    override suspend fun setPushGateway(
        config: FcmClientConfig,
        serviceAccountJson: String,
    ): Outcome<HostingRefusal> {
        val key = serviceAccountJson.trim()
        if (!keys.isServiceAccount(key)) return Outcome.Refused(HostingRefusal.InvalidServiceAccountJson)
        return when (keys.checkFcmAccess(key, config.projectId)) {
            FcmAccess.GRANTED -> write { it.copy(pushGateway = HostedPushGateway(config, key)) }
            FcmAccess.DENIED -> Outcome.Refused(HostingRefusal.AccessDenied)
            FcmAccess.UNKNOWN -> Outcome.Refused(HostingRefusal.AccessNotChecked)
        }
    }

    override suspend fun removePushGateway(): Outcome<HostingRefusal> = write { it.copy(pushGateway = null) }

    private suspend fun write(change: (HostedServices) -> HostedServices): Outcome<HostingRefusal> =
        if (store.update(change)) Outcome.Published else Outcome.Refused(HostingRefusal.FileUnreadable)
}
