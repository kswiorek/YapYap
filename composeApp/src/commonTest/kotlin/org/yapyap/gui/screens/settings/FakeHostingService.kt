package org.yapyap.gui.screens.settings

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.hosting.HostedIceServer
import org.yapyap.orchestrator.runtime.hosting.HostedServicesView
import org.yapyap.orchestrator.runtime.hosting.HostingRefusal
import org.yapyap.orchestrator.runtime.hosting.HostingService
import org.yapyap.protocol.envelopes.FcmClientConfig

/** A change [FakeHostingService] was asked for. */
sealed interface HostingCall {
    data class SetIceServer(val server: HostedIceServer) : HostingCall
    data object RemoveIceServer : HostingCall
    data class SetPushGateway(val config: FcmClientConfig, val serviceAccountJson: String) : HostingCall
    data object RemovePushGateway : HostingCall
}

/**
 * A [HostingService] that records each change in [calls] and applies it to [services]. [refusal] refuses every change,
 * [failure] makes it throw, and while [gate] is set a change waits for it to complete.
 */
class FakeHostingService : HostingService {
    override val services = MutableStateFlow<HostedServicesView?>(HostedServicesView(null, null))
    override val fileReadable = MutableStateFlow(true)

    val calls = mutableListOf<HostingCall>()
    var refusal: HostingRefusal? = null
    var failure: Exception? = null
    var gate: CompletableDeferred<Unit>? = null

    override suspend fun setIceServer(server: HostedIceServer): Outcome<HostingRefusal> =
        change(HostingCall.SetIceServer(server)) { it.copy(iceServer = server) }

    override suspend fun removeIceServer(): Outcome<HostingRefusal> =
        change(HostingCall.RemoveIceServer) { it.copy(iceServer = null) }

    override suspend fun setPushGateway(config: FcmClientConfig, serviceAccountJson: String): Outcome<HostingRefusal> =
        change(HostingCall.SetPushGateway(config, serviceAccountJson)) { it.copy(pushGateway = config) }

    override suspend fun removePushGateway(): Outcome<HostingRefusal> =
        change(HostingCall.RemovePushGateway) { it.copy(pushGateway = null) }

    private suspend fun change(
        call: HostingCall,
        apply: (HostedServicesView) -> HostedServicesView,
    ): Outcome<HostingRefusal> {
        calls += call
        gate?.await()
        failure?.let { throw it }
        refusal?.let { return Outcome.Refused(it) }
        services.value = apply(checkNotNull(services.value))
        return Outcome.Published
    }
}
