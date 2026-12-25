package org.yapyap.gui.screens.settings

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.globalevent.GlobalEventRefusal
import org.yapyap.orchestrator.runtime.push.AlertTargetRefusal
import org.yapyap.orchestrator.runtime.push.LocalPushTargetView
import org.yapyap.orchestrator.runtime.push.PushGatewayView
import org.yapyap.orchestrator.runtime.push.PushService
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.routing.router.PushGatewayStats

/** A push target as the chain holds it. */
sealed interface PublishedTarget {
    data object None : PublishedTarget

    data class Fcm(val projectId: String, val token: String) : PublishedTarget

    data class UnifiedPush(val endpointUrl: String) : PublishedTarget

    data class Alert(val endpointUrl: String) : PublishedTarget
}

/**
 * A [PushService] that publishes like the core: a target equal to the committed one publishes nothing. [published]
 * records every change; [refusal], when set, refuses every target call.
 */
class FakePushService(gateways: List<PushGatewayView>? = emptyList()) : PushService {
    override val gateways = MutableStateFlow(gateways)

    private val _localTarget = MutableStateFlow<LocalPushTargetView>(LocalPushTargetView.None)
    override val localTarget: StateFlow<LocalPushTargetView> = _localTarget.asStateFlow()

    override val localGateway = MutableStateFlow<PushGatewayStats?>(null)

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

    /** When set, refuses [registerAlertTarget] with it. */
    var alertRefusal: AlertTargetRefusal? = null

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

    override suspend fun registerAlertTarget(endpointUrl: String): Outcome<AlertTargetRefusal> {
        alertRefusal?.let { return Outcome.Refused(it) }
        val view = LocalPushTargetView.UnifiedPush("push.example")
        return when (val outcome = publish(PublishedTarget.Alert(endpointUrl), view)) {
            Outcome.Published -> Outcome.Published
            is Outcome.Refused -> Outcome.Refused(AlertTargetRefusal.NotPublished(outcome.reason))
        }
    }

    override suspend fun clearPushTarget(): Outcome<GlobalEventRefusal> =
        publish(PublishedTarget.None, LocalPushTargetView.None)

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
