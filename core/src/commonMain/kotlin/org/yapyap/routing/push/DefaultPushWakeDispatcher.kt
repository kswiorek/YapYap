package org.yapyap.routing.push

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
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
import org.yapyap.routing.outbound.SystemSender
import org.yapyap.routing.router.RouterService
import org.yapyap.routing.router.RoutingContext
import org.yapyap.transport.push.PushSendResult
import org.yapyap.transport.push.WebPushClient

/**
 * The sender side of push. [wake] only queues the request; each one is planned and sent in its own guarded
 * coroutine, so a slow gateway or endpoint never holds up the send that asked for it, or another wake.
 *
 * A plan that finds a route opens the device's window (`RouterConfig.pushWakeCoalesce`) before sending, and the
 * send is abandoned when the window ends: by then the next wake may go, carrying the same news. A direct WebPush
 * endpoint that answers unregistered isn't posted to again until its device publishes another target.
 */
internal class DefaultPushWakeDispatcher(
    private val ctx: RoutingContext,
    private val systemSender: SystemSender,
    private val webPush: WebPushClient,
    /** This device's own gateway, for a target that names it: no packet needs to leave the device. */
    private val localGateway: PushGatewayService,
) : PushWakeDispatcher, RouterService {

    private class Request(val device: PeerId, val urgency: PushWakeUrgency)

    /** Where one wake goes. */
    private sealed interface Route {
        /** As a [SystemPayload.PushWake] to the gateway [gateway] names, possibly this device. */
        data class Gateway(val gateway: PeerId) : Route

        /** Posted straight to the target's WebPush endpoint, without VAPID. */
        class Direct(val target: PushTarget.UnifiedPush) : Route
    }

    private val requests = Channel<Request>(Channel.UNLIMITED)
    private val windows = WakeCoalescer(ctx.clock)
    private val stale = StalePushTargets()

    override fun wake(device: PeerId, urgency: PushWakeUrgency) {
        requests.trySend(Request(device, urgency))
    }

    override fun runIn(scope: CoroutineScope): List<Job> = listOf(
        scope.launch {
            for (request in requests) {
                launch {
                    guarded(
                        LogComponent.ROUTER,
                        LogEvent.PUSH_WAKE_FAILED,
                        "Push wake failed",
                        fields = mapOf("targetDeviceId" to request.device, "urgency" to request.urgency),
                        level = LogLevel.WARN,
                    ) { dispatch(request.device, request.urgency) }
                }
            }
        },
    )

    private suspend fun dispatch(device: PeerId, urgency: PushWakeUrgency) {
        // A device with a link gets what was sent over it; one coming up is the woken device arriving.
        if (device == ctx.localDeviceId || ctx.peerLinks.linksOf(device).isNotEmpty()) return
        val target = ctx.devices.getPushTarget(device) ?: return
        val route = routeOf(device, target) ?: return
        val window = ctx.routerConfig.value.pushWakeCoalesce(urgency)
        if (!windows.tryOpen(device, urgency, window)) return
        val sent = withTimeoutOrNull(window) { send(device, urgency, route) }
        if (sent == null) {
            AppLog.warn(
                component = LogComponent.ROUTER,
                event = LogEvent.PUSH_WAKE_FAILED,
                message = "Push wake abandoned at the end of its window",
                fields = mapOf("targetDeviceId" to device, "urgency" to urgency),
            )
        }
    }

    /** Where a wake for [target] goes, or null when it can't go anywhere now. */
    private suspend fun routeOf(device: PeerId, target: PushTarget): Route? = when (target) {
        is PushTarget.Fcm -> gatewayRoute(device, target.gatewayDeviceId)
        is PushTarget.UnifiedPush -> when {
            target.gatewayDeviceId != null -> gatewayRoute(device, target.gatewayDeviceId)
            stale.isStale(device, target) -> drop(device, "its endpoint is unregistered")
            else -> Route.Direct(target)
        }
        // The directory never hands one out: a target this version can't use is no target.
        is PushTarget.Unknown -> null
    }

    private suspend fun gatewayRoute(device: PeerId, gateway: PeerId): Route? =
        if (gateway == ctx.localDeviceId || ctx.devices.isActive(gateway)) {
            Route.Gateway(gateway)
        } else {
            drop(device, "its push gateway is not an active device")
        }

    private suspend fun send(device: PeerId, urgency: PushWakeUrgency, route: Route) {
        val fields = mapOf("targetDeviceId" to device, "urgency" to urgency)
        when (route) {
            is Route.Gateway -> {
                val wake = SystemPayload.PushWake(targetDeviceId = device, urgency = urgency)
                if (route.gateway == ctx.localDeviceId) {
                    localGateway.onPushWake(ctx.localDeviceId, wake)
                } else {
                    systemSender.sendPushWake(route.gateway, wake)
                }
                AppLog.debug(
                    component = LogComponent.ROUTER,
                    event = LogEvent.PUSH_WAKE_SENT,
                    message = "Push wake sent to the gateway",
                    fields = fields + ("gateway" to route.gateway),
                )
            }

            is Route.Direct -> {
                val ttl = ctx.routerConfig.value.pushWakeTtl(urgency)
                when (val result = webPush.sendWake(route.target, urgency, ttl, vapid = null)) {
                    PushSendResult.Delivered -> AppLog.debug(
                        component = LogComponent.ROUTER,
                        event = LogEvent.PUSH_WAKE_SENT,
                        message = "Push wake posted",
                        fields = fields,
                    )

                    PushSendResult.TokenUnregistered -> {
                        stale.markStale(device, route.target)
                        AppLog.info(
                            component = LogComponent.ROUTER,
                            event = LogEvent.PUSH_WAKE_FAILED,
                            message = "WebPush endpoint is unregistered; not posted to again until its device " +
                                "publishes another",
                            fields = fields,
                        )
                    }

                    PushSendResult.AuthFailed,
                    PushSendResult.QuotaExceeded,
                    is PushSendResult.Rejected,
                    is PushSendResult.TransientFailure -> AppLog.warn(
                        component = LogComponent.ROUTER,
                        event = LogEvent.PUSH_WAKE_FAILED,
                        message = "Push wake not accepted",
                        fields = fields + ("result" to result),
                    )
                }
            }
        }
    }

    private fun drop(device: PeerId, reason: String): Route? {
        AppLog.debug(
            component = LogComponent.ROUTER,
            event = LogEvent.PUSH_WAKE_DROPPED,
            message = "Push wake not sent: $reason",
            fields = mapOf("targetDeviceId" to device),
        )
        return null
    }
}
