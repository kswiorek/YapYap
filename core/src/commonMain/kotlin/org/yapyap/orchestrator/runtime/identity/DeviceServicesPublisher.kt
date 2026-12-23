package org.yapyap.orchestrator.runtime.identity

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
 *
 * `SetDeviceServices` replaces the whole list, so this is its only publisher. The push-gateway entry comes from the
 * push setup ([publishPushGateway]) and stays as committed when the setting changes, as the configured services do
 * when the gateway does. One publish at a time: each starts from the committed list.
 */
internal class DeviceServicesPublisher(
    private val config: StateFlow<OrchestratorConfig>,
    private val projector: GlobalEventProjector,
    private val identityReader: IdentityReader,
) {
    private val lock = Mutex()

    fun start(scope: CoroutineScope): Job = scope.launch {
        // Conflated, never cut short: a publish changes the state itself, before it is broadcast.
        merge(
            config.map { it.offeredServices }.distinctUntilChanged(),
            projector.stateChanges,
        ).conflate().collect { publishIfChanged(config.value.offeredServices) }
    }

    /**
     * Makes [entry] this device's push-gateway entry, or withdraws it when null, and leaves the other services as
     * they are. Publishes nothing when the chain holds it already.
     *
     * @throws org.yapyap.orchestrator.dag.DagException when the publish is refused.
     */
    suspend fun publishPushGateway(entry: DeviceService.PushGateway?) {
        val local = checkNotNull(identityReader.getLocalDeviceIdentity()) { "no local device" }.deviceId
        lock.withLock {
            val committed = identityReader.getDeviceServices(local)
            publish(committed, committed.filterNot { it is DeviceService.PushGateway } + listOfNotNull(entry))
        }
    }

    /** Publishes [services] unless they are [committed] already; in the order the store reads them back, by kind. */
    private suspend fun publish(committed: List<DeviceService>, services: List<DeviceService>) {
        val list = services.sortedBy { it.kindWire }
        if (committed != list) projector.publishSetDeviceServices(list)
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
            lock.withLock {
                val committed = identityReader.getDeviceServices(local.deviceId)
                publish(committed, offered + listOfNotNull(DeviceService.pushGatewayIn(committed)))
            }
        }
    }
}
