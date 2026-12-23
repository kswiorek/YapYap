package org.yapyap.orchestrator.push

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.logging.LogLevel
import org.yapyap.logging.guarded
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.hosting.HostedPushGateway
import org.yapyap.orchestrator.hosting.HostedServicesStore

/**
 * Asks Google about each push gateway key the services file brings, and logs the answer: an owner who edited the file
 * has no form to tell them that their key can't push. Until Google lets the key in it is asked again, less and less
 * often, since the network may not be up yet and a new key or role takes a while to count; only a new answer is logged.
 * It changes nothing: the gateway is offered either way.
 */
internal class PushGatewayKeyCheck(
    private val store: HostedServicesStore,
    private val keys: PushGatewayKeys,
    private val config: StateFlow<OrchestratorConfig>,
) {
    fun start(scope: CoroutineScope): Job = scope.launch {
        store.services.map { it?.pushGateway }.distinctUntilChanged().collectLatest { gateway ->
            if (gateway != null) askUntilGranted(gateway)
        }
    }

    private suspend fun askUntilGranted(gateway: HostedPushGateway) {
        var logged: FcmAccess? = null
        var attempts = 0
        while (true) {
            val access = ask(gateway)
            if (access != logged) report(gateway, access)
            if (access == FcmAccess.GRANTED) return
            logged = access
            delay(config.value.pushGatewayKeyCheckDelayAfter(attempts++))
        }
    }

    private suspend fun ask(gateway: HostedPushGateway): FcmAccess {
        var access = FcmAccess.UNKNOWN
        guarded(
            component = LogComponent.ORCHESTRATOR,
            event = LogEvent.PUSH_GATEWAY_KEY_CHECKED,
            message = "Asking Google about the push gateway's key failed",
            level = LogLevel.WARN,
        ) { access = keys.checkFcmAccess(gateway.serviceAccountJson, gateway.fcm.projectId) }
        return access
    }

    private fun report(gateway: HostedPushGateway, access: FcmAccess) {
        val fields = mapOf("fcmProjectId" to gateway.fcm.projectId)
        val component = LogComponent.ORCHESTRATOR
        val event = LogEvent.PUSH_GATEWAY_KEY_CHECKED
        when (access) {
            FcmAccess.GRANTED -> AppLog.info(component, event, "The push gateway's key works", fields)
            FcmAccess.DENIED ->
                AppLog.warn(component, event, "Google does not let the push gateway's key push for the project", fields)

            FcmAccess.UNKNOWN ->
                AppLog.warn(component, event, "Google did not answer whether the push gateway's key works", fields)
        }
    }
}
