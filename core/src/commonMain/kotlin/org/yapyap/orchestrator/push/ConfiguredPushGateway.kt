package org.yapyap.orchestrator.push

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.logging.LogLevel
import org.yapyap.logging.guarded
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.push.PushGatewayConfigRefusal

/**
 * Sets a relay up as a push provider from its settings, as the desktop's form does from what the user enters: through
 * [PushGatewaySetup], at start and on every change of [OrchestratorConfig.pushGateway]. The settings are all a relay
 * has, so emptying them turns the gateway off. Incomplete or refused ones leave it as it was, and so does a settings
 * file that can't be read ([settingsRead] is false), which says nothing about what its owner wants.
 *
 * What may pass by itself is tried again, after `OrchestratorConfig.pushGatewaySetupRetryDelay` and then doubling: setup
 * still running, Google or the keyring not answering, and also a key Google denies, since a new key or role takes a
 * while to count there.
 */
internal class ConfiguredPushGateway(
    private val config: StateFlow<OrchestratorConfig>,
    private val settingsRead: StateFlow<Boolean>,
    private val setup: PushGatewaySetup,
    private val gate: PushGatewayGate,
) {
    fun start(scope: CoroutineScope): Job = scope.launch {
        // Read first: it turns true only after the settings it speaks of are in the config.
        combine(settingsRead, config) { _, _ -> if (settingsRead.value) config.value.pushGateway else null }
            .distinctUntilChanged()
            .collectLatest { settings -> if (settings != null) apply(settings) }
    }

    private suspend fun apply(settings: PushGatewaySettings) {
        var reported: PushGatewayConfigRefusal? = null
        var attempts = 0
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
                        refusal == null || refusal == PushGatewayConfigRefusal.InvalidServiceAccountJson
                    }
                }
            }
            if (settled == true) return
            delay(config.value.pushGatewaySetupRetryDelayAfter(attempts++))
        }
    }

    /** False when the withdrawal can't be published yet. */
    private suspend fun turnOff(): Boolean = gate.publishRefusal() == null && setup.disable() == Outcome.Published

    private suspend fun configure(settings: PushGatewaySettings.Fcm): PushGatewayConfigRefusal? =
        gate.configRefusal() ?: when (val outcome = setup.configureFcm(settings.config, settings.serviceAccountJson)) {
            Outcome.Published -> null
            is Outcome.Refused -> outcome.reason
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
            PushGatewayConfigRefusal.AccessDenied -> "Google does not let the service account key push for the project; tried again later"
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
