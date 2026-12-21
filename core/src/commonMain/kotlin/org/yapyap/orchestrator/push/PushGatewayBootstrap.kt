package org.yapyap.orchestrator.push

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.yapyap.crypto.identity.LocalIdentity
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.logging.guarded
import org.yapyap.orchestrator.fold.global.GlobalEventProjector
import org.yapyap.orchestrator.fold.global.IdentityStateChange
import org.yapyap.orchestrator.identity.IdentityReader
import org.yapyap.orchestrator.runtime.Outcome

/**
 * Sets up the push gateway at start, in every node mode: a headless node has no runtime, so this is how it gets one.
 * Once this device is confirmed by the global chain (at once on an established node, when the fold commits its own
 * Add event on a new one), it applies the import [imports] holds, if any, and then [PushGatewaySetup.reconcile]s
 * the committed gateway entry with the keyring.
 *
 * An applied import is deleted. One that is invalid or refused is logged and kept, so the operator can fix it and
 * restart. A step that throws (a keyring or file error) is logged and the next one still runs: none of them may take
 * the node down.
 */
internal class PushGatewayBootstrap(
    private val pushGatewaySetup: PushGatewaySetup,
    private val imports: PushGatewayImportSource,
    private val projector: GlobalEventProjector,
    private val identityReader: IdentityReader,
    private val localIdentity: LocalIdentity,
) {
    private var job: Job? = null

    fun start(scope: CoroutineScope) {
        if (job?.isActive == true) return
        job = scope.launch {
            guardedStep("Push gateway setup couldn't wait for this device") { awaitConfirmation() } ?: return@launch
            guardedStep("Push gateway import failed") { applyImport() }
            guardedStep("Push gateway check against the keyring failed") { pushGatewaySetup.reconcile() }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    /** Returns once the global chain confirms this device: at once when it already has. */
    private suspend fun awaitConfirmation() = coroutineScope {
        val local = localIdentity.getLocalDeviceId()
        // Subscribed before the look below (an undispatched start runs up to the subscription), so the commit that
        // confirms a new device can't fall between the two.
        val confirmation = launch(start = CoroutineStart.UNDISPATCHED) {
            projector.stateChanges.first { it is IdentityStateChange.DeviceAdded && it.deviceId == local }
        }
        if (identityReader.isDeviceProvisional(local)) confirmation.join() else confirmation.cancel()
    }

    private suspend fun applyImport() {
        val import = when (val read = imports.read()) {
            PushGatewayImportRead.None -> return
            is PushGatewayImportRead.Invalid -> return failed("Push gateway import file is invalid", read.problem)
            is PushGatewayImportRead.Ready -> read.import
        }
        val outcome: Outcome<Any> = when (import) {
            is PushGatewayImport.Fcm -> pushGatewaySetup.configureFcm(
                projectId = import.projectId,
                applicationId = import.applicationId,
                apiKey = import.apiKey,
                gcmSenderId = import.gcmSenderId,
                serviceAccountJson = import.serviceAccountJson,
            )

            PushGatewayImport.VapidOnly -> pushGatewaySetup.enableVapidOnly()
            PushGatewayImport.Off -> pushGatewaySetup.disable()
        }
        when (outcome) {
            Outcome.Published -> {
                imports.remove()
                AppLog.info(
                    component = LogComponent.ORCHESTRATOR,
                    event = LogEvent.PUSH_GATEWAY_CHANGED,
                    message = "Push gateway import applied and deleted",
                    fields = mapOf("import" to import),
                )
            }

            is Outcome.Refused -> failed("Push gateway import refused", outcome.reason)
        }
    }

    private fun failed(message: String, problem: Any) {
        AppLog.error(
            component = LogComponent.ORCHESTRATOR,
            event = LogEvent.PUSH_GATEWAY_SETUP_FAILED,
            message = "$message; the file is kept until the next start",
            fields = mapOf("problem" to problem),
        )
    }

    private inline fun <T> guardedStep(message: String, block: () -> T): T? =
        guarded(LogComponent.ORCHESTRATOR, LogEvent.PUSH_GATEWAY_SETUP_FAILED, message, block = block)
}
