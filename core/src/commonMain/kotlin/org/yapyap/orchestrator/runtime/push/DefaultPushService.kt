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
import org.yapyap.orchestrator.push.PushGatewaySetup
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.globalevent.GlobalEventRefusal
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.DeviceService
import org.yapyap.protocol.envelopes.FcmClientConfig
import org.yapyap.protocol.envelopes.PushTarget
import org.yapyap.routing.router.LocalPushGateway
import org.yapyap.routing.router.PushGatewayStats
import kotlin.io.encoding.Base64

/**
 * The push runtime over the committed device services and push targets. The views are re-read at start and on every
 * committed global fold; the local gateway's status also follows the router's [pushGateway] stats. Gateway changes
 * go through [pushGatewaySetup]; this device's push target is published here, through the projector.
 */
internal class DefaultPushService(
    private val identityReader: IdentityReader,
    private val projector: GlobalEventProjector,
    private val localIdentity: LocalIdentity,
    private val onboardingState: StateFlow<OnboardingState>,
    private val pushGatewaySetup: PushGatewaySetup,
    private val pushGateway: LocalPushGateway,
) : PushService {

    private val _gateways = MutableStateFlow<List<PushGatewayView>>(emptyList())
    override val gateways: StateFlow<List<PushGatewayView>> = _gateways.asStateFlow()

    private val _localTarget = MutableStateFlow<LocalPushTargetView>(LocalPushTargetView.None)
    override val localTarget: StateFlow<LocalPushTargetView> = _localTarget.asStateFlow()

    private val _localGatewayStatus = MutableStateFlow<LocalPushGatewayStatus>(LocalPushGatewayStatus.Disabled)
    override val localGatewayStatus: StateFlow<LocalPushGatewayStatus> = _localGatewayStatus.asStateFlow()

    /** This device's committed gateway entry, which the status combines with the router's stats. */
    private val localEntry = MutableStateFlow<DeviceService.PushGateway?>(null)

    private var collectJob: Job? = null

    fun start(scope: CoroutineScope) {
        if (collectJob?.isActive == true) return
        collectJob = scope.launch {
            refresh()
            launch { projector.stateChanges.collect { refresh() } }
            launch {
                combine(localEntry, pushGateway.stats, ::statusOf).collect { _localGatewayStatus.value = it }
            }
        }
    }

    fun stop() {
        collectJob?.cancel()
        collectJob = null
    }

    override suspend fun registerFcmTarget(gatewayDeviceId: PeerId, token: String): Outcome<GlobalEventRefusal> {
        val target = PushTarget.Fcm(gatewayDeviceId, token)
        notReady()?.let { return it }
        gatewayRefusal(gatewayDeviceId) { it.fcm != null }?.let { return it }
        return publishTarget(target)
    }

    override suspend fun registerUnifiedPushTarget(
        endpointUrl: String,
        p256dhPublicKey: ByteArray,
        authSecret: ByteArray,
        gatewayDeviceId: PeerId?,
    ): Outcome<GlobalEventRefusal> {
        val target = PushTarget.UnifiedPush(endpointUrl, p256dhPublicKey, authSecret, gatewayDeviceId)
        notReady()?.let { return it }
        if (gatewayDeviceId != null) gatewayRefusal(gatewayDeviceId) { it.vapidPublicKey != null }?.let { return it }
        return publishTarget(target)
    }

    override suspend fun clearPushTarget(): Outcome<GlobalEventRefusal> {
        notReady()?.let { return it }
        return publishTarget(null)
    }

    override suspend fun configureFcmGateway(
        projectId: String,
        applicationId: String,
        apiKey: String,
        gcmSenderId: String,
        serviceAccountJson: String,
    ): Outcome<PushGatewayConfigRefusal> {
        if (onboardingState.value.inProgress) return Outcome.Refused(PushGatewayConfigRefusal.NotOnboarded)
        return pushGatewaySetup.configureFcm(projectId, applicationId, apiKey, gcmSenderId, serviceAccountJson)
    }

    override suspend fun enableVapidOnlyGateway(): Outcome<PushGatewayConfigRefusal> {
        if (onboardingState.value.inProgress) return Outcome.Refused(PushGatewayConfigRefusal.NotOnboarded)
        return pushGatewaySetup.enableVapidOnly()
    }

    override suspend fun disableGateway(): Outcome<GlobalEventRefusal> {
        if (onboardingState.value.inProgress) return Outcome.Refused(GlobalEventRefusal.OnboardingActive)
        return pushGatewaySetup.disable()
    }

    /** The refusal for publishing as this device now: still onboarding, or not confirmed by the chain yet. */
    private suspend fun notReady(): Outcome<GlobalEventRefusal>? = when {
        onboardingState.value.inProgress -> Outcome.Refused(GlobalEventRefusal.OnboardingActive)
        identityReader.isDeviceProvisional(localIdentity.getLocalDeviceId()) ->
            Outcome.Refused(GlobalEventRefusal.NotReady)

        else -> null
    }

    /** Null when [device] offers a push gateway that [serves]; the refusal otherwise. */
    private suspend fun gatewayRefusal(
        device: PeerId,
        serves: (DeviceService.PushGateway) -> Boolean,
    ): Outcome<GlobalEventRefusal>? {
        val gateway = identityReader.getActiveDeviceServices()[device].orEmpty()
            .filterIsInstance<DeviceService.PushGateway>()
            .firstOrNull()
        return when {
            gateway != null && serves(gateway) -> null
            identityReader.getDeviceStatus(device) != IdentityStatus.ACTIVE ->
                Outcome.Refused(GlobalEventRefusal.TargetNotFound)

            else -> Outcome.Refused(GlobalEventRefusal.TargetNotEligible)
        }
    }

    /** Publishes [target] as this device's push target, or nothing when the chain holds it already. */
    private suspend fun publishTarget(target: PushTarget?): Outcome<GlobalEventRefusal> {
        if (identityReader.getPushTarget(localIdentity.getLocalDeviceId()) == target) return Outcome.Published
        return try {
            projector.publishSetPushTarget(target)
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
        _gateways.value = services
            .mapNotNull { (device, offered) ->
                val gateway = offered.filterIsInstance<DeviceService.PushGateway>().firstOrNull()
                val owner = ownerOf[device]
                if (gateway == null || owner == null) {
                    null
                } else {
                    PushGatewayView(
                        deviceId = device,
                        ownerAccountId = owner.accountId,
                        ownerDisplayName = owner.displayName,
                        fcm = gateway.fcm?.let(::publicConfigOf),
                        vapidPublicKey = gateway.vapidPublicKey?.let(base64Url::encode),
                    )
                }
            }
            .sortedWith(compareBy({ it.ownerDisplayName }, { it.ownerAccountId.id }, { it.deviceId.id }))
        _localTarget.value = targetViewOf(identityReader.getPushTarget(local))
        localEntry.value = services[local].orEmpty().filterIsInstance<DeviceService.PushGateway>().firstOrNull()
    }

    private fun statusOf(entry: DeviceService.PushGateway?, stats: PushGatewayStats): LocalPushGatewayStatus =
        if (entry == null) {
            LocalPushGatewayStatus.Disabled
        } else {
            LocalPushGatewayStatus.Active(
                fcmProjectId = entry.fcm?.projectId,
                hasVapid = entry.vapidPublicKey != null,
                wakesForwarded = stats.forwarded,
                lastFailure = stats.lastFailure,
                lastFailureAt = stats.lastFailureAt,
            )
        }

    private fun targetViewOf(target: PushTarget?): LocalPushTargetView = when (target) {
        null -> LocalPushTargetView.None
        is PushTarget.Fcm -> LocalPushTargetView.Fcm(target.gatewayDeviceId)
        is PushTarget.UnifiedPush -> LocalPushTargetView.UnifiedPush(hostOf(target.endpointUrl), target.gatewayDeviceId)
        // Never committed: the store keeps no target of a kind this version can't use.
        is PushTarget.Unknown -> LocalPushTargetView.None
    }

    private fun publicConfigOf(config: FcmClientConfig) =
        FcmGatewayPublicConfig(config.projectId, config.applicationId, config.apiKey, config.gcmSenderId)

    /** The host (and port) of an https endpoint: what follows the scheme, up to the path, query or fragment. */
    private fun hostOf(endpointUrl: String): String =
        endpointUrl.removePrefix("https://").takeWhile { it != '/' && it != '?' && it != '#' }.substringAfter('@')

    private companion object {
        val base64Url: Base64 = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)
    }
}
