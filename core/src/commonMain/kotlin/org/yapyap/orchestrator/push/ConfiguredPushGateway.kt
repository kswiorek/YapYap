package org.yapyap.orchestrator.push

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.yapyap.crypto.identity.LocalIdentity
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.logging.LogLevel
import org.yapyap.logging.guarded
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.identity.IdentityReader
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.push.PushGatewayConfigRefusal
import org.yapyap.protocol.envelopes.DeviceService

/**
 * Sets a relay up as a push provider from its settings, as the desktop's form does from what the user enters: through
 * [PushGatewaySetup], at start and on every change of [OrchestratorConfig.pushGateway]. The settings are all a relay
 * has, so emptying them turns the gateway off; incomplete or refused ones leave it as it was.
 *
 * What may pass by itself (setup still running, Google or the keyring not answering) is tried again every
 * `OrchestratorConfig.pushGatewaySetupRetryDelay`. A key that is wrong stays refused until the settings change or the
 * relay restarts.
 */
internal class ConfiguredPushGateway(
    private val config: StateFlow<OrchestratorConfig>,
    private val setup: PushGatewaySetup,
    private val gate: PushGatewayGate,
    private val identityReader: IdentityReader,
    private val localIdentity: LocalIdentity,
) {
    fun start(scope: CoroutineScope): Job = scope.launch {
        config.map { it.pushGateway }.distinctUntilChanged().collectLatest { settings ->
            var reported: PushGatewayConfigRefusal? = null
            while (true) {
                val settled = guarded(
                    component = LogComponent.ORCHESTRATOR,
                    event = LogEvent.PUSH_GATEWAY_SETUP_FAILED,
                    message = "Applying the push gateway settings failed; tried again later",
                    level = LogLevel.WARN,
                ) {
                    when (settings) {
                        PushGatewaySettings.None -> turnOff()
                        PushGatewaySettings.Incomplete -> {
                            reportIncomplete()
                            true
                        }

                        is PushGatewaySettings.Fcm -> {
                            val refusal = configure(settings)
                            if (refusal != null && refusal != reported) report(refusal)
                            reported = refusal
                            refusal == null || !mayPass(refusal)
                        }
                    }
                }
                if (settled == true) break
                delay(config.value.pushGatewaySetupRetryDelay)
            }
        }
    }

    /** Withdraws the gateway of earlier settings; false when that can't be published yet. */
    private suspend fun turnOff(): Boolean {
        if (gate.publishRefusal() != null) return false
        val services = identityReader.getDeviceServices(localIdentity.getLocalDeviceId())
        if (DeviceService.pushGatewayIn(services) == null) return true
        return setup.disable() == Outcome.Published
    }

    private suspend fun configure(settings: PushGatewaySettings.Fcm): PushGatewayConfigRefusal? =
        gate.configRefusal() ?: when (val outcome = setup.configureFcm(settings.config, settings.serviceAccountJson)) {
            Outcome.Published -> null
            is Outcome.Refused -> outcome.reason
        }

    private fun mayPass(refusal: PushGatewayConfigRefusal): Boolean = when (refusal) {
        PushGatewayConfigRefusal.NotOnboarded,
        PushGatewayConfigRefusal.AccessNotChecked,
        PushGatewayConfigRefusal.KeyringUnavailable,
        is PushGatewayConfigRefusal.PublishFailed,
        -> true

        PushGatewayConfigRefusal.InvalidServiceAccountJson,
        PushGatewayConfigRefusal.AccessDenied,
        -> false
    }

    private fun reportIncomplete() = AppLog.warn(
        component = LogComponent.ORCHESTRATOR,
        event = LogEvent.PUSH_GATEWAY_SETUP_FAILED,
        message = "The push gateway settings are incomplete and not used: they need all of the project's identifiers " +
                "and its service account key",
    )

    /** The log is the only place a relay can say what is wrong with its settings. */
    private fun report(refusal: PushGatewayConfigRefusal) {
        val message = when (refusal) {
            PushGatewayConfigRefusal.NotOnboarded -> return
            PushGatewayConfigRefusal.InvalidServiceAccountJson -> "the service account key is not a key file from Google"
            PushGatewayConfigRefusal.AccessDenied -> "Google does not let the service account key push for the project"
            PushGatewayConfigRefusal.AccessNotChecked -> "Google did not answer; tried again later"
            PushGatewayConfigRefusal.KeyringUnavailable -> "the keyring did not answer; tried again later"
            is PushGatewayConfigRefusal.PublishFailed -> "it could not be published yet; tried again later"
        }
        AppLog.warn(
            component = LogComponent.ORCHESTRATOR,
            event = LogEvent.PUSH_GATEWAY_SETUP_FAILED,
            message = "Push gateway not set up: $message",
        )
    }
}
