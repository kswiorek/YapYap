package org.yapyap.routing.push

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.logging.LogLevel
import org.yapyap.logging.guarded
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.PushTarget
import org.yapyap.protocol.envelopes.PushWakeUrgency
import org.yapyap.protocol.envelopes.SystemPayload
import org.yapyap.routing.push.port.PushGatewayCredentialsProvider
import org.yapyap.routing.router.LocalPushGateway
import org.yapyap.routing.router.PushGatewayFailure
import org.yapyap.routing.router.PushGatewayStats
import org.yapyap.routing.router.RouterService
import org.yapyap.routing.router.RoutingContext
import org.yapyap.transport.push.FcmClient
import org.yapyap.transport.push.FcmServiceAccount
import org.yapyap.transport.push.PushSendResult
import org.yapyap.transport.push.VapidKeyPair
import org.yapyap.transport.push.WebPushClient
import kotlin.time.Duration

/**
 * The push gateway. [onPushWake] checks a wake inline: the source and the target are ACTIVE, the target's committed
 * push target names this device, the target isn't marked unregistered, and no wake for the same target and urgency
 * went out within `RouterConfig.pushGatewayCoalesce`. What passes is handed to a background send, at most
 * `pushGatewayMaxInFlight` at once, each abandoned when its window ends.
 *
 * The secrets are read from the keyring on first use and kept until [reloadCredentials]. Keeping the parsed
 * [FcmServiceAccount] is what lets the FCM sender reuse its access token. A read that finds nothing is tried again
 * on the next wake.
 */
internal class DefaultPushGatewayService(
    private val ctx: RoutingContext,
    private val fcm: FcmClient,
    private val webPush: WebPushClient,
    private val credentials: PushGatewayCredentialsProvider,
) : PushGatewayService, LocalPushGateway, RouterService {

    private class Send(
        val source: PeerId,
        val device: PeerId,
        val target: PushTarget,
        val urgency: PushWakeUrgency,
        val window: Duration,
    )

    private val sends = Channel<Send>(Channel.UNLIMITED)
    private val windows = WakeCoalescer(ctx.clock)
    private val stale = StalePushTargets()
    private val statsFlow = MutableStateFlow(PushGatewayStats())

    private val credentialsLock = Mutex()
    private var cachedFcmAccount: FcmServiceAccount? = null
    private var cachedVapidKeys: VapidKeyPair? = null

    override val stats: StateFlow<PushGatewayStats> = statsFlow.asStateFlow()

    override suspend fun onPushWake(source: PeerId, wake: SystemPayload.PushWake) {
        val device = wake.targetDeviceId
        val urgency = wake.urgency
        if (!ctx.devices.isActive(source)) return drop(source, device, urgency, "source is not an active device")
        if (!ctx.devices.isActive(device)) return drop(source, device, urgency, "target is not an active device")
        val target = ctx.devices.getPushTarget(device)
        if (target == null || gatewayOf(target) != ctx.localDeviceId) {
            return drop(source, device, urgency, "target does not name this gateway")
        }
        if (stale.isStale(device, target)) return drop(source, device, urgency, "target is unregistered")
        val window = ctx.routerConfig.value.pushGatewayCoalesce(urgency)
        if (!windows.tryOpen(device, urgency, window)) {
            return drop(source, device, urgency, "target was woken within the window")
        }
        sends.trySend(Send(source, device, target, urgency, window))
    }

    override fun runIn(scope: CoroutineScope): List<Job> = listOf(
        scope.launch {
            val inFlight = Semaphore(ctx.routerConfig.value.pushGatewayMaxInFlight)
            for (send in sends) {
                launch {
                    val fields = mapOf("targetDeviceId" to send.device, "urgency" to send.urgency)
                    val done = guarded(
                        LogComponent.ROUTER,
                        LogEvent.PUSH_WAKE_FAILED,
                        "Push gateway failed to forward a wake",
                        fields = fields,
                        level = LogLevel.WARN,
                    ) {
                        // Past its window the next wake may go, and it carries the same news.
                        withTimeoutOrNull(send.window) { inFlight.withPermit { forward(send) } }
                    }
                    if (done == null) {
                        AppLog.warn(
                            component = LogComponent.ROUTER,
                            event = LogEvent.PUSH_WAKE_FAILED,
                            message = "Push gateway abandoned a wake at the end of its window",
                            fields = fields,
                        )
                    }
                }
            }
        },
    )

    private suspend fun forward(send: Send) {
        val ttl = ctx.routerConfig.value.pushWakeTtl(send.urgency)
        val result = when (val target = send.target) {
            is PushTarget.Fcm -> {
                val account = fcmAccount() ?: return drop(send.source, send.device, send.urgency, "no FCM key")
                fcm.sendWake(account, target, send.urgency, ttl)
            }
            // Every configured gateway holds a VAPID key, so without one this device runs no gateway.
            is PushTarget.UnifiedPush -> {
                val vapid = vapidKeys() ?: return drop(send.source, send.device, send.urgency, "no VAPID key")
                webPush.sendWake(target, send.urgency, ttl, vapid)
            }
            // Names no gateway, so onPushWake never lets one through.
            is PushTarget.Unknown -> return
        }
        record(send, result)
    }

    private suspend fun record(send: Send, result: PushSendResult) {
        val fields = mapOf("targetDeviceId" to send.device, "urgency" to send.urgency, "result" to result)
        val failure = when (result) {
            PushSendResult.Delivered -> {
                statsFlow.update { it.copy(forwarded = it.forwarded + 1) }
                AppLog.debug(
                    component = LogComponent.ROUTER,
                    event = LogEvent.PUSH_WAKE_SENT,
                    message = "Push gateway forwarded a wake",
                    fields = fields,
                )
                return
            }

            PushSendResult.TokenUnregistered -> {
                stale.markStale(send.device, send.target)
                AppLog.info(
                    component = LogComponent.ROUTER,
                    event = LogEvent.PUSH_WAKE_FAILED,
                    message = "Push target is unregistered; not pushed again until its device publishes another",
                    fields = fields,
                )
                PushGatewayFailure.TOKEN_UNREGISTERED
            }

            PushSendResult.AuthFailed -> notAccepted(fields, PushGatewayFailure.AUTH_FAILED)
            PushSendResult.QuotaExceeded -> notAccepted(fields, PushGatewayFailure.QUOTA_EXCEEDED)
            is PushSendResult.Rejected -> notAccepted(fields, PushGatewayFailure.REJECTED)
            is PushSendResult.TransientFailure -> notAccepted(fields, PushGatewayFailure.TRANSIENT_FAILURE)
        }
        val at = ctx.clock.now()
        statsFlow.update { it.copy(lastFailure = failure, lastFailureAt = at) }
    }

    private fun notAccepted(fields: Map<String, Any?>, failure: PushGatewayFailure): PushGatewayFailure {
        AppLog.warn(
            component = LogComponent.ROUTER,
            event = LogEvent.PUSH_WAKE_FAILED,
            message = "Push gateway wake not accepted",
            fields = fields,
        )
        return failure
    }

    override suspend fun reloadCredentials() {
        credentialsLock.withLock {
            cachedFcmAccount = null
            cachedVapidKeys = null
        }
    }

    private suspend fun fcmAccount(): FcmServiceAccount? = credentialsLock.withLock {
        cachedFcmAccount ?: credentials.fcmServiceAccountJson()
            ?.let { json -> parsed("FCM service account") { FcmServiceAccount.parse(json.decodeToString()) } }
            ?.also { cachedFcmAccount = it }
    }

    private suspend fun vapidKeys(): VapidKeyPair? = credentialsLock.withLock {
        cachedVapidKeys ?: credentials.vapidPrivateKey()
            ?.let { pkcs8 -> parsed("VAPID private key") { VapidKeyPair.decodePrivateKey(pkcs8) } }
            ?.also { cachedVapidKeys = it }
    }

    /** [parse]'s result, or null when the stored secret is unusable. The parsers' messages name a field, never the secret. */
    private inline fun <T> parsed(what: String, parse: () -> T): T? = guarded(
        component = LogComponent.ROUTER,
        event = LogEvent.PUSH_WAKE_FAILED,
        message = "The push gateway's stored $what is unusable",
        block = parse,
    )

    private fun drop(source: PeerId, device: PeerId, urgency: PushWakeUrgency, reason: String) {
        AppLog.debug(
            component = LogComponent.ROUTER,
            event = LogEvent.PUSH_WAKE_DROPPED,
            message = "Push gateway dropped a wake: $reason",
            fields = mapOf("source" to source, "targetDeviceId" to device, "urgency" to urgency),
        )
    }

    private fun gatewayOf(target: PushTarget): PeerId? = when (target) {
        is PushTarget.Fcm -> target.gatewayDeviceId
        is PushTarget.UnifiedPush -> target.gatewayDeviceId
        is PushTarget.Unknown -> null
    }
}
