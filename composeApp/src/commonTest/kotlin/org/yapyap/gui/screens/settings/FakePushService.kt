package org.yapyap.gui.screens.settings

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.globalevent.GlobalEventRefusal
import org.yapyap.orchestrator.runtime.push.LocalPushGatewayStatus
import org.yapyap.orchestrator.runtime.push.LocalPushTargetView
import org.yapyap.orchestrator.runtime.push.PushGatewayConfigRefusal
import org.yapyap.orchestrator.runtime.push.PushGatewayView
import org.yapyap.orchestrator.runtime.push.PushService
import org.yapyap.protocol.PeerId

/** A push target as the chain holds it. */
sealed interface PublishedTarget {
    data object None : PublishedTarget

    data class Fcm(val gatewayDeviceId: PeerId, val token: String) : PublishedTarget

    data class UnifiedPush(val endpointUrl: String, val gatewayDeviceId: PeerId?) : PublishedTarget
}

/** A gateway call [FakePushService] took, in order. */
sealed interface GatewayCall {
    data class ConfigureFcm(
        val projectId: String,
        val applicationId: String,
        val apiKey: String,
        val gcmSenderId: String,
        val serviceAccountJson: String,
    ) : GatewayCall

    data object EnableVapidOnly : GatewayCall

    data object Disable : GatewayCall
}

/**
 * A [PushService] that publishes like the core: a target equal to the committed one publishes nothing. [published]
 * records every change; [refusal], when set, refuses every target call and [disableGateway].
 *
 * Its gateway records each call in [gatewayCalls] and moves [localGatewayStatus] as the core would. [configRefusal]
 * refuses the two configuring calls, [gatewayFailure] makes every gateway call throw, and while [gatewayGate] is set
 * a gateway call waits for it to complete.
 */
class FakePushService(gateways: List<PushGatewayView> = emptyList()) : PushService {
    override val gateways = MutableStateFlow(gateways)

    private val _localTarget = MutableStateFlow<LocalPushTargetView>(LocalPushTargetView.None)
    override val localTarget: StateFlow<LocalPushTargetView> = _localTarget.asStateFlow()

    override val localGatewayStatus = MutableStateFlow<LocalPushGatewayStatus>(LocalPushGatewayStatus.Disabled)

    var target: PublishedTarget = PublishedTarget.None
        private set
    val published = mutableListOf<PublishedTarget>()
    var refusal: GlobalEventRefusal? = null

    val gatewayCalls = mutableListOf<GatewayCall>()
    var configRefusal: PushGatewayConfigRefusal? = null
    var gatewayFailure: Exception? = null
    var gatewayGate: CompletableDeferred<Unit>? = null

    override suspend fun registerFcmTarget(gatewayDeviceId: PeerId, token: String): Outcome<GlobalEventRefusal> =
        publish(PublishedTarget.Fcm(gatewayDeviceId, token), LocalPushTargetView.Fcm(gatewayDeviceId))

    override suspend fun registerUnifiedPushTarget(
        endpointUrl: String,
        p256dhPublicKey: ByteArray,
        authSecret: ByteArray,
        gatewayDeviceId: PeerId?,
    ): Outcome<GlobalEventRefusal> = publish(
        PublishedTarget.UnifiedPush(endpointUrl, gatewayDeviceId),
        LocalPushTargetView.UnifiedPush("push.example", gatewayDeviceId),
    )

    override suspend fun clearPushTarget(): Outcome<GlobalEventRefusal> =
        publish(PublishedTarget.None, LocalPushTargetView.None)

    override suspend fun configureFcmGateway(
        projectId: String,
        applicationId: String,
        apiKey: String,
        gcmSenderId: String,
        serviceAccountJson: String,
    ): Outcome<PushGatewayConfigRefusal> {
        gatewayCall(GatewayCall.ConfigureFcm(projectId, applicationId, apiKey, gcmSenderId, serviceAccountJson))
        configRefusal?.let { return Outcome.Refused(it) }
        localGatewayStatus.value = active(projectId)
        return Outcome.Published
    }

    override suspend fun enableVapidOnlyGateway(): Outcome<PushGatewayConfigRefusal> {
        gatewayCall(GatewayCall.EnableVapidOnly)
        configRefusal?.let { return Outcome.Refused(it) }
        localGatewayStatus.value = active(fcmProjectId = null)
        return Outcome.Published
    }

    override suspend fun disableGateway(): Outcome<GlobalEventRefusal> {
        gatewayCall(GatewayCall.Disable)
        refusal?.let { return Outcome.Refused(it) }
        localGatewayStatus.value = LocalPushGatewayStatus.Disabled
        return Outcome.Published
    }

    private suspend fun gatewayCall(call: GatewayCall) {
        gatewayCalls += call
        gatewayGate?.await()
        gatewayFailure?.let { throw it }
    }

    private fun active(fcmProjectId: String?) = LocalPushGatewayStatus.Active(
        fcmProjectId = fcmProjectId,
        hasVapid = true,
        wakesForwarded = 0,
        lastFailure = null,
        lastFailureAt = null,
    )

    private fun publish(next: PublishedTarget, view: LocalPushTargetView): Outcome<GlobalEventRefusal> {
        refusal?.let { return Outcome.Refused(it) }
        if (next != target) {
            target = next
            published += next
            _localTarget.value = view
        }
        return Outcome.Published
    }
}
