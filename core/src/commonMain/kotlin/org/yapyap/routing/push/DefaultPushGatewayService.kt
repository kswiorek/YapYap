package org.yapyap.routing.push

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.PushTarget
import org.yapyap.routing.push.port.PushGatewayCredentialsProvider
import org.yapyap.routing.router.LocalPushGateway
import org.yapyap.routing.router.PushGatewayFailure
import org.yapyap.routing.router.PushGatewayStats
import org.yapyap.routing.router.RoutingContext
import org.yapyap.transport.push.FcmClient
import org.yapyap.transport.push.FcmServiceAccount
import org.yapyap.transport.push.PushSendResult
import org.yapyap.transport.push.WebPushClient
import kotlin.time.Instant

/**
 * [PushGatewayService] and [LocalPushGateway]. Pushes to one phone go one at a time: a request that comes while
 * another is being sent waits for that result, takes it when the push was accepted, and is sent itself otherwise. At
 * most `RouterConfig.pushGatewayMaxInFlight` pushes run at once.
 *
 * The service-account key is parsed again only when it changed: keeping the parsed [FcmServiceAccount] is what lets
 * the FCM sender reuse its access token.
 */
internal class DefaultPushGatewayService(
    private val ctx: RoutingContext,
    private val fcm: FcmClient,
    private val webPush: WebPushClient,
    private val credentials: PushGatewayCredentialsProvider,
) : PushGatewayService, LocalPushGateway {

    /** One phone's pushes; [acceptedAt] is the last one the push service took. */
    private class Slot {
        val lock = Mutex()
        var acceptedAt: Instant? = null
    }

    private val slotsLock = Mutex()
    private val slots = HashMap<PeerId, Slot>()
    private val inFlight = Semaphore(ctx.routerConfig.value.pushGatewayMaxInFlight)
    private val stale = StalePushTargets()
    private val statsFlow = MutableStateFlow(PushGatewayStats())

    private val fcmAccountLock = Mutex()

    /** The key file [fcmAccount] parsed last, with what it holds; guarded by [fcmAccountLock]. */
    private var parsedFcmAccount: Pair<String, FcmServiceAccount?>? = null

    override val stats: StateFlow<PushGatewayStats> = statsFlow.asStateFlow()

    override suspend fun serves(phone: PeerId): Boolean = ctx.devices.getPushTarget(phone)?.let { serves(it) } == true

    private suspend fun serves(target: PushTarget): Boolean = when (target) {
        is PushTarget.Fcm -> ctx.localDeviceId in ctx.devices.getPushProviders(target)
        is PushTarget.UnifiedPush -> ctx.routerConfig.value.forwardUnifiedPush
        is PushTarget.Unknown -> false
    }

    override suspend fun forward(source: PeerId, phone: PeerId, until: Instant): WakeAnswer {
        if (!ctx.devices.isActive(source)) return decline(source, phone, "source is not an active device")
        if (!ctx.devices.isActive(phone)) return decline(source, phone, "target is not an active device")
        val target = ctx.devices.getPushTarget(phone) ?: return decline(source, phone, "target has no push target")
        if (!serves(target)) return decline(source, phone, "this device can't push to the target")
        if (stale.isStale(phone, target)) return decline(source, phone, "target is unregistered")
        val slot = slotsLock.withLock { slots.getOrPut(phone) { Slot() } }
        return slot.lock.withLock {
            val now = ctx.clock.now()
            val last = slot.acceptedAt
            // A push accepted in the future (the clock went back) counts as long ago.
            if (last != null && last <= now && now - last < ctx.routerConfig.value.pushGatewayCoalesce) {
                return@withLock WakeAnswer.ACCEPTED
            }
            if (now >= until) return@withLock WakeAnswer.UNAVAILABLE
            val result = withTimeoutOrNull(ctx.routerConfig.value.pushGatewaySendTimeout) {
                inFlight.withPermit { push(target) }
            } ?: PushSendResult.TransientFailure(statusCode = null, detail = "timeout")
            answer(phone, target, slot, result)
        }
    }

    private suspend fun push(target: PushTarget): PushSendResult {
        val ttl = ctx.routerConfig.value.pushWakeTtl
        return when (target) {
            // Offered without a key: the services file can't be read since start, or the entry is about to be withdrawn.
            is PushTarget.Fcm -> fcmAccount()?.let { fcm.sendWake(it, target, ttl) } ?: PushSendResult.AuthFailed
            is PushTarget.UnifiedPush -> webPush.sendWake(target, ttl)
            is PushTarget.Unknown -> error("serves() refuses a target of an unknown kind")
        }
    }

    private suspend fun answer(phone: PeerId, target: PushTarget, slot: Slot, result: PushSendResult): WakeAnswer {
        val fields = mapOf("phone" to phone, "result" to result)
        val failure = when (result) {
            PushSendResult.Delivered -> {
                slot.acceptedAt = ctx.clock.now()
                statsFlow.update { it.copy(forwarded = it.forwarded + 1) }
                AppLog.debug(LogComponent.ROUTER, LogEvent.PUSH_WAKE_SENT, "Push accepted by its service", fields)
                return WakeAnswer.ACCEPTED
            }

            PushSendResult.TokenUnregistered -> PushGatewayFailure.TOKEN_UNREGISTERED
            PushSendResult.AuthFailed -> PushGatewayFailure.AUTH_FAILED
            PushSendResult.QuotaExceeded -> PushGatewayFailure.QUOTA_EXCEEDED
            is PushSendResult.Rejected -> PushGatewayFailure.REJECTED
            is PushSendResult.TransientFailure -> PushGatewayFailure.TRANSIENT_FAILURE
        }
        AppLog.warn(LogComponent.ROUTER, LogEvent.PUSH_WAKE_FAILED, "Push not accepted by its service", fields)
        val at = ctx.clock.now()
        statsFlow.update { it.copy(lastFailure = failure, lastFailureAt = at) }
        if (failure != PushGatewayFailure.TOKEN_UNREGISTERED) return WakeAnswer.UNAVAILABLE
        stale.markStale(phone, target)
        return WakeAnswer.DECLINED
    }

    private fun decline(source: PeerId, phone: PeerId, reason: String): WakeAnswer {
        AppLog.debug(
            component = LogComponent.ROUTER,
            event = LogEvent.PUSH_WAKE_DROPPED,
            message = "Push declined: $reason",
            fields = mapOf("source" to source, "phone" to phone),
        )
        return WakeAnswer.DECLINED
    }

    private suspend fun fcmAccount(): FcmServiceAccount? = fcmAccountLock.withLock {
        val json = credentials.fcmServiceAccountJson() ?: return@withLock null
        parsedFcmAccount?.takeIf { it.first == json }?.let { return@withLock it.second }
        parsed(json).also { parsedFcmAccount = json to it }
    }

    /** Null when the key is unusable. The parser's messages name a field, never the secret. */
    private suspend fun parsed(json: String): FcmServiceAccount? = try {
        FcmServiceAccount.parse(json)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        AppLog.warn(
            component = LogComponent.ROUTER,
            event = LogEvent.PUSH_WAKE_FAILED,
            message = "The FCM service account is unusable",
            fields = mapOf("error" to e.message),
        )
        null
    }
}
