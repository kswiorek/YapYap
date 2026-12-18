package org.yapyap.orchestrator.runtime.identity

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.fold.global.GlobalEventProjector
import org.yapyap.orchestrator.identity.IdentityReader
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.envelopes.DeviceService

/**
 * Publishes the services this device offers (docs/headless/plan.md §9.2): when the configured list differs from the
 * committed one, appends `SetDeviceServices`; the fold makes it the device's list. Checked at start, on every change
 * of the setting and on every identity change (the local device becoming confirmed, a publish that failed), and only
 * once the local device is confirmed and active: before that a publish would be refused or void.
 */
internal class DeviceServicesPublisher(
    private val config: StateFlow<OrchestratorConfig>,
    private val projector: GlobalEventProjector,
    private val identityReader: IdentityReader,
) {
    fun start(scope: CoroutineScope): Job = scope.launch {
        merge(config.map { offered(it) }.distinctUntilChanged(), projector.stateChanges.map { offered(config.value) })
            .collectLatest { publishIfChanged(it) }
    }

    private suspend fun publishIfChanged(offered: List<DeviceService>) {
        try {
            val local = identityReader.getLocalDeviceIdentity() ?: return
            if (identityReader.getDeviceStatus(local.deviceId) != IdentityStatus.ACTIVE) return
            if (identityReader.isDeviceProvisional(local.deviceId)) return
            if (identityReader.getDeviceServices(local.deviceId) == offered) return
            projector.publishSetDeviceServices(offered)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            AppLog.warn(
                component = LogComponent.ORCHESTRATOR,
                event = LogEvent.MAINTENANCE_FAILED,
                message = "Publishing this device's services failed; retried on the next identity change",
                fields = mapOf("error" to e.toString()),
            )
        }
    }

    /** The configured services: the ICE server when it has urls. */
    private fun offered(config: OrchestratorConfig): List<DeviceService> =
        if (config.iceServerUrls.isEmpty()) {
            emptyList()
        } else {
            listOf(
                DeviceService.IceServer(
                    urls = config.iceServerUrls,
                    username = config.iceServerUsername.ifEmpty { null },
                    credential = config.iceServerCredential.ifEmpty { null },
                ),
            )
        }
}
