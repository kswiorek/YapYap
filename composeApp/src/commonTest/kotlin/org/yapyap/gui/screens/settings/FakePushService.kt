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
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.FcmClientConfig

/** A push target as the chain holds it. */
sealed interface PublishedTarget {
    data object None : PublishedTarget

    data class Fcm(val projectId: String, val token: String) : PublishedTarget

    data class UnifiedPush(val endpointUrl: String) : PublishedTarget
}

/** A gateway call [FakePushService] took, in order. */
sealed interface GatewayCall {
    data class ConfigureFcm(val config: FcmClientConfig, val serviceAccountJson: String) : GatewayCall

    data object Disable : GatewayCall
}

/**
 * A [PushService] that publishes like the core: a target equal to the committed one publishes nothing. [published]
 * records every change; [refusal], when set, refuses every target call and [disableGateway].
 *
 * Its gateway records each call in [gatewayCalls] and moves [localGatewayStatus] as the core would. [configRefusal]
 * refuses the configuring call, [gatewayFailure] makes every gateway call throw, and while [gatewayGate] is set
 * a gateway call waits for it to complete.
 */
class FakePushService(gateways: List<PushGatewayView> = emptyList()) : PushService {
    override val gateways = MutableStateFlow(gateways)

    private val _localTarget = MutableStateFlow<LocalPushTargetView>(LocalPushTargetView.None)
    override val localTarget: StateFlow<LocalPushTargetView> = _localTarget.asStateFlow()

    override val localGatewayStatus = MutableStateFlow<LocalPushGatewayStatus>(LocalPushGatewayStatus.Disabled)

    override val activeElsewhere = MutableStateFlow(false)
    override val unwakeableAccounts = MutableStateFlow<Set<AccountId>>(emptySet())

    /** Every activity told, in order. */
    val activity = mutableListOf<Boolean>()

    override fun setActive(active: Boolean) {
        activity += active
    }

    override suspend fun handOver(roomId: RoomId, messages: Collection<MessageId>) = error("only the notifier does")

    var target: PublishedTarget = PublishedTarget.None
        private set
    val published = mutableListOf<PublishedTarget>()
    var refusal: GlobalEventRefusal? = null

    val gatewayCalls = mutableListOf<GatewayCall>()
    var configRefusal: PushGatewayConfigRefusal? = null
    var gatewayFailure: Exception? = null
    var gatewayGate: CompletableDeferred<Unit>? = null

    override suspend fun registerFcmTarget(projectId: String, token: String): Outcome<GlobalEventRefusal> =
        publish(PublishedTarget.Fcm(projectId, token), LocalPushTargetView.Fcm(projectId))

    override suspend fun registerUnifiedPushTarget(
        endpointUrl: String,
        p256dhPublicKey: ByteArray,
        authSecret: ByteArray,
    ): Outcome<GlobalEventRefusal> = publish(
        PublishedTarget.UnifiedPush(endpointUrl),
        LocalPushTargetView.UnifiedPush("push.example"),
    )

    override suspend fun clearPushTarget(): Outcome<GlobalEventRefusal> =
        publish(PublishedTarget.None, LocalPushTargetView.None)

    override suspend fun configureFcmGateway(
        config: FcmClientConfig,
        serviceAccountJson: String,
    ): Outcome<PushGatewayConfigRefusal> {
        gatewayCall(GatewayCall.ConfigureFcm(config, serviceAccountJson))
        configRefusal?.let { return Outcome.Refused(it) }
        localGatewayStatus.value = active(config.projectId)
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

    private fun active(fcmProjectId: String) = LocalPushGatewayStatus.Active(
        fcmProjectId = fcmProjectId,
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
