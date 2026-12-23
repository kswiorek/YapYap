package org.yapyap.orchestrator.runtime.identity

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.logging.LogLevel
import org.yapyap.logging.guarded
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.fold.global.GlobalEventProjector
import org.yapyap.orchestrator.identity.IdentityReader
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.envelopes.DeviceService

/**
 * Publishes the services this device offers (docs/headless/plan.md §9.2): when [OrchestratorConfig.offeredServices]
 * differs from the committed list, appends `SetDeviceServices`; the fold makes it the device's list. Checked at start,
 * on every change of the setting and on every identity change (the local device becoming confirmed, a publish that
 * failed), and only once the local device is confirmed and active: before that a publish would be refused or void.
 */
internal class DeviceServicesPublisher(
    private val config: StateFlow<OrchestratorConfig>,
    private val projector: GlobalEventProjector,
    private val identityReader: IdentityReader,
) {
    fun start(scope: CoroutineScope): Job = scope.launch {
        // Conflated, never cut short: a publish changes the state itself, before it is broadcast.
        merge(
            config.map { it.offeredServices }.distinctUntilChanged(),
            projector.stateChanges,
        ).conflate().collect { publishIfChanged(config.value.offeredServices) }
    }

    private suspend fun publishIfChanged(offered: List<DeviceService>) {
        guarded(
            component = LogComponent.ORCHESTRATOR,
            event = LogEvent.DEVICE_SERVICES_PUBLISH_FAILED,
            message = "Publishing this device's services failed; retried on the next identity change",
            level = LogLevel.WARN,
        ) {
            val local = identityReader.getLocalDeviceIdentity() ?: return
            if (identityReader.getDeviceStatus(local.deviceId) != IdentityStatus.ACTIVE) return
            if (identityReader.isDeviceProvisional(local.deviceId)) return
            if (identityReader.getDeviceServices(local.deviceId) == offered) return
            projector.publishSetDeviceServices(offered)
        }
    }
}
