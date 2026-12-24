package org.yapyap.orchestrator.runtime.identity

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.logging.LogLevel
import org.yapyap.logging.guarded
import org.yapyap.orchestrator.fold.global.GlobalEventProjector
import org.yapyap.orchestrator.hosting.HostedServicesStore
import org.yapyap.orchestrator.identity.IdentityReader
import org.yapyap.protocol.IdentityStatus

/**
 * Publishes the services this device hosts (docs/modules/headless/plan.md §9.2): when what [store] offers differs from the
 * committed list, appends `SetDeviceServices`; the fold makes it the device's list. Checked at start, on every change
 * of the services file and on every identity change (the local device becoming confirmed, a publish that failed), and
 * only once the local device is confirmed and active: before that a publish would be refused or void.
 *
 * While the file has not been read since start, the committed list stays: nothing is published or withdrawn.
 * `SetDeviceServices` replaces the whole list, so this is its only publisher.
 */
internal class DeviceServicesPublisher(
    private val store: HostedServicesStore,
    private val projector: GlobalEventProjector,
    private val identityReader: IdentityReader,
) {
    fun start(scope: CoroutineScope): Job = scope.launch {
        // Conflated, never cut short: a publish changes the state itself, before it is broadcast.
        merge(store.services, projector.stateChanges).conflate().collect { publishIfChanged() }
    }

    private suspend fun publishIfChanged() {
        guarded(
            component = LogComponent.ORCHESTRATOR,
            event = LogEvent.DEVICE_SERVICES_PUBLISH_FAILED,
            message = "Publishing this device's services failed; retried on the next identity change",
            level = LogLevel.WARN,
        ) {
            val hosted = store.services.value ?: return
            val local = identityReader.getLocalDeviceIdentity() ?: return
            if (identityReader.getDeviceStatus(local.deviceId) != IdentityStatus.ACTIVE) return
            if (identityReader.isDeviceProvisional(local.deviceId)) return
            if (identityReader.getDeviceServices(local.deviceId) == hosted.offered) return
            projector.publishSetDeviceServices(hosted.offered)
            AppLog.info(
                component = LogComponent.ORCHESTRATOR,
                event = LogEvent.DEVICE_SERVICES_PUBLISHED,
                message = "This device's services were published",
                fields = mapOf(
                    "iceServerUrls" to hosted.iceServer?.urls,
                    "fcmProjectId" to hosted.pushGateway?.fcm?.projectId,
                ),
            )
        }
    }
}
