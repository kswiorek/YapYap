package org.yapyap.orchestrator.push

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.logging.LogLevel
import org.yapyap.logging.guarded
import org.yapyap.orchestrator.hosting.HostedPushGateway
import org.yapyap.orchestrator.hosting.HostedServicesStore

/**
 * Asks Google once about each push gateway key the services file brings, at the start too, and logs the answer: an owner
 * who edited the file has no form to tell them that their key can't push. It changes nothing: the gateway is offered
 * either way, and a push that Google refuses is logged as well.
 */
internal class PushGatewayKeyCheck(
    private val store: HostedServicesStore,
    private val keys: PushGatewayKeys,
) {
    fun start(scope: CoroutineScope): Job = scope.launch {
        store.services.mapNotNull { it?.pushGateway }.distinctUntilChanged().collect { gateway ->
            guarded(
                component = LogComponent.ORCHESTRATOR,
                event = LogEvent.PUSH_GATEWAY_KEY_CHECKED,
                message = "Asking Google about the push gateway's key failed",
                level = LogLevel.WARN,
            ) { report(gateway, keys.checkFcmAccess(gateway.serviceAccountJson, gateway.fcm.projectId)) }
        }
    }

    private fun report(gateway: HostedPushGateway, access: FcmAccess) {
        val fields = mapOf("fcmProjectId" to gateway.fcm.projectId)
        val component = LogComponent.ORCHESTRATOR
        val event = LogEvent.PUSH_GATEWAY_KEY_CHECKED
        when (access) {
            FcmAccess.GRANTED -> AppLog.info(component, event, "The push gateway's key works", fields)
            FcmAccess.DENIED, FcmAccess.UNUSABLE_KEY ->
                AppLog.warn(component, event, "Google does not let the push gateway's key push for the project", fields)

            FcmAccess.UNKNOWN ->
                AppLog.warn(component, event, "Google did not answer whether the push gateway's key works", fields)
        }
    }
}
