package org.yapyap.orchestrator.runtime.push

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import org.yapyap.crypto.identity.LocalIdentity
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.orchestrator.OnboardingState
import org.yapyap.orchestrator.dag.DagException
import org.yapyap.orchestrator.fold.global.GlobalEventProjector
import org.yapyap.orchestrator.identity.IdentityReader
import org.yapyap.orchestrator.push.AlertEndpointAnswer
import org.yapyap.orchestrator.push.AlertEndpoints
import org.yapyap.orchestrator.push.PhoneHandover
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.globalevent.GlobalEventRefusal
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.DeviceService
import org.yapyap.protocol.envelopes.PushTarget
import org.yapyap.routing.router.OwnDevices
import org.yapyap.routing.router.Push
import org.yapyap.routing.router.PushGatewayStats

/**
 * The push runtime over the committed device services and push targets. The views are re-read at start and on every
 * committed global fold; this device's gateway also follows the router's stats. This
 * device's push target is published here, through the projector.
 */
internal class DefaultPushService(
    private val identityReader: IdentityReader,
    private val projector: GlobalEventProjector,
    private val localIdentity: LocalIdentity,
    private val onboardingState: StateFlow<OnboardingState>,
    private val push: Push,
    private val alertEndpoints: AlertEndpoints,
    private val ownDevices: OwnDevices,
    private val phoneHandover: PhoneHandover,
) : PushService {

    private val _gateways = MutableStateFlow<List<PushGatewayView>?>(null)
    override val gateways: StateFlow<List<PushGatewayView>?> = _gateways.asStateFlow()

    private val _localTarget = MutableStateFlow<LocalPushTargetView>(LocalPushTargetView.None)
    override val localTarget: StateFlow<LocalPushTargetView> = _localTarget.asStateFlow()

    /** Whether the chain holds a gateway entry of this device. */
    private val offersGateway = MutableStateFlow(false)

    private val _localGateway = MutableStateFlow<PushGatewayStats?>(null)
    override val localGateway: StateFlow<PushGatewayStats?> = _localGateway.asStateFlow()

    private var collectJob: Job? = null

    fun start(scope: CoroutineScope) {
        if (collectJob?.isActive == true) return
        phoneHandover.start(scope)
        collectJob = scope.launch {
            refresh()
            launch { projector.stateChanges.collect { refresh() } }
            launch {
                combine(offersGateway, push.gatewayStats) { offers, stats -> stats.takeIf { offers } }
                    .collect { _localGateway.value = it }
            }
        }
    }

    suspend fun stop() {
        collectJob?.cancel()
        collectJob = null
        phoneHandover.stop()
    }

    override val unwakeableAccounts: StateFlow<Set<AccountId>> get() = push.unwakeableAccounts

    override val activeElsewhere: StateFlow<Boolean> get() = ownDevices.activeElsewhere

    override fun setActive(active: Boolean) = phoneHandover.setActive(active)

    override suspend fun handOver(roomId: RoomId, messages: Collection<MessageId>) =
        phoneHandover.onAlertable(roomId, messages)

    override suspend fun registerFcmTarget(projectId: String, token: String): Outcome<GlobalEventRefusal> {
        val target = PushTarget.Fcm(projectId, token)
        publishRefusal()?.let { return Outcome.Refused(it) }
        // The committed state, not the [gateways] view, which follows it a moment later.
        if (identityReader.getPushProviders(target).isEmpty()) return Outcome.Refused(GlobalEventRefusal.TargetNotEligible)
        return publishTarget(target)
    }

    override suspend fun registerUnifiedPushTarget(
        endpointUrl: String,
        p256dhPublicKey: ByteArray,
        authSecret: ByteArray,
    ): Outcome<GlobalEventRefusal> {
        val target = PushTarget.UnifiedPush(endpointUrl, p256dhPublicKey, authSecret)
        publishRefusal()?.let { return Outcome.Refused(it) }
        return publishTarget(target)
    }

    override suspend fun registerAlertTarget(endpointUrl: String): Outcome<AlertTargetRefusal> {
        val target = try {
            val marked = PushTarget.UnifiedPush.alertsOnlyEndpoint(endpointUrl)
            // The committed target keeps its keys, so the same endpoint again publishes nothing.
            committedTarget(marked) ?: alertEndpoints.targetFor(marked)
        } catch (_: IllegalArgumentException) {
            return Outcome.Refused(AlertTargetRefusal.InvalidEndpoint)
        }
        // Before the trial, so that no notification promises what can't be published.
        publishRefusal()?.let { return Outcome.Refused(AlertTargetRefusal.NotPublished(it)) }
        return when (alertEndpoints.tryOut(target)) {
            AlertEndpointAnswer.REFUSED -> Outcome.Refused(AlertTargetRefusal.EndpointRefused)
            AlertEndpointAnswer.UNKNOWN -> Outcome.Refused(AlertTargetRefusal.EndpointNotReached)
            AlertEndpointAnswer.ACCEPTED -> when (val published = publishTarget(target)) {
                Outcome.Published -> Outcome.Published
                is Outcome.Refused -> Outcome.Refused(AlertTargetRefusal.NotPublished(published.reason))
            }
        }
    }

    /** This device's committed UnifiedPush target if it is at [endpointUrl]. */
    private suspend fun committedTarget(endpointUrl: String): PushTarget.UnifiedPush? =
        (identityReader.getPushTarget(localIdentity.getLocalDeviceId()) as? PushTarget.UnifiedPush)
            ?.takeIf { it.endpointUrl == endpointUrl }

    override suspend fun clearPushTarget(): Outcome<GlobalEventRefusal> {
        publishRefusal()?.let { return Outcome.Refused(it) }
        return publishTarget(null)
    }

    /** Why this device can't publish its push target now, or null when it can. */
    private suspend fun publishRefusal(): GlobalEventRefusal? = when {
        onboardingState.value.inProgress -> GlobalEventRefusal.OnboardingActive
        identityReader.isDeviceProvisional(localIdentity.getLocalDeviceId()) -> GlobalEventRefusal.NotReady
        else -> null
    }

    /** Publishes [target] as this device's push target, or nothing when the chain holds it already. */
    private suspend fun publishTarget(target: PushTarget?): Outcome<GlobalEventRefusal> {
        if (identityReader.getPushTarget(localIdentity.getLocalDeviceId()) == target) return Outcome.Published
        return try {
            projector.publishSetPushTarget(target)
            AppLog.info(
                component = LogComponent.ORCHESTRATOR,
                event = LogEvent.PUSH_TARGET_PUBLISHED,
                message = if (target == null) "This device's push target was cleared" else "This device's push target was published",
                fields = mapOf("target" to targetViewOf(target), "gatewaysOffered" to _gateways.value?.size),
            )
            Outcome.Published
        } catch (e: DagException) {
            AppLog.warn(
                component = LogComponent.ORCHESTRATOR,
                event = LogEvent.APPEND_REFUSED,
                message = "Push target not published while syncing",
                fields = mapOf("reason" to e.message),
            )
            Outcome.Refused(GlobalEventRefusal.NotReady)
        }
    }

    private suspend fun refresh() {
        val local = localIdentity.getLocalDeviceId()
        val services = identityReader.getActiveDeviceServices()
        val accounts = identityReader.getAllAccounts()
        val ownerOf = accounts.flatMap { account -> account.devices.map { it.deviceId to account } }.toMap()
        // Before the gateways: who sees those decides by both.
        _localTarget.value = targetViewOf(identityReader.getPushTarget(local))
        _gateways.value = services
            .mapNotNull { (device, offered) ->
                val gateway = DeviceService.pushGatewayIn(offered)
                val owner = ownerOf[device]
                if (gateway == null || owner == null) {
                    null
                } else {
                    PushGatewayView(
                        deviceId = device,
                        ownerAccountId = owner.accountId,
                        ownerDisplayName = owner.displayName,
                        fcm = gateway.fcm,
                    )
                }
            }
            .sortedWith(compareBy({ it.ownerDisplayName }, { it.ownerAccountId.id }, { it.deviceId.id }))
        offersGateway.value = DeviceService.pushGatewayIn(services[local].orEmpty()) != null
    }

    private fun targetViewOf(target: PushTarget?): LocalPushTargetView = when (target) {
        null -> LocalPushTargetView.None
        is PushTarget.Fcm -> LocalPushTargetView.Fcm(target.projectId)
        is PushTarget.UnifiedPush -> LocalPushTargetView.UnifiedPush(hostOf(target.endpointUrl))
        // Never committed: the store keeps no target of a kind this version can't use.
        is PushTarget.Unknown -> LocalPushTargetView.None
    }

    /** The host (and port) of an https endpoint: what follows the scheme, up to the path, query or fragment. */
    private fun hostOf(endpointUrl: String): String =
        endpointUrl.removePrefix("https://").takeWhile { it != '/' && it != '?' && it != '#' }.substringAfter('@')
}
