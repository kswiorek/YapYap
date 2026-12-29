package org.yapyap.routing.own

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.yapyap.logging.LogEvent
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.MAX_DECLINED_CALLS
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.SystemPayload
import org.yapyap.routing.link.LinkedStateTeller
import org.yapyap.routing.link.LinkedStates
import org.yapyap.routing.outbound.SystemSender
import org.yapyap.routing.router.Audience
import org.yapyap.routing.router.OwnDevices
import org.yapyap.routing.router.RouterService
import org.yapyap.routing.router.RoutingContext
import kotlin.time.Instant

/**
 * [OwnDevices] over one SYSTEM packet, sent to the account's own devices over their open links ([LinkedStateTeller]). It
 * asks for no ACK and gets no relay copy, since a device without a link is not in use and gets the state once it has one.
 *
 * After a device's last link closed, that its user is active there holds for
 * [org.yapyap.routing.router.RouterConfig.ownDeviceGrace] more, so that a short interruption changes nothing. The calls
 * declined there hold for [org.yapyap.routing.router.RouterConfig.ownDeviceDeclinesKept], so that they are taken back
 * only by a device that is still there.
 */
internal class OwnDeviceService(
    private val ctx: RoutingContext,
    systemSender: SystemSender,
) : OwnDevices, OwnDeviceInbound, RouterService {
    /** What this device says; null until it has something to say, which a relay never has. */
    private val own = MutableStateFlow<SystemPayload.OwnDeviceState?>(null)

    private val teller = LinkedStateTeller(
        ctx, own, ::ownDevices, LogEvent.OWN_DEVICE_STATE_SENT, systemSender::sendOwnDeviceState,
    )

    private val _activeElsewhere = MutableStateFlow(false)
    override val activeElsewhere: StateFlow<Boolean> = _activeElsewhere.asStateFlow()

    private val _declinedElsewhere = MutableStateFlow<Set<RoomId>>(emptySet())
    override val declinedElsewhere: StateFlow<Set<RoomId>> = _declinedElsewhere.asStateFlow()

    /** What each own device said last, while it holds. */
    private val heard = LinkedStates<SystemPayload.OwnDeviceState>(
        ctx,
        fades = {
            val config = ctx.routerConfig.value
            listOf(
                LinkedStates.Fade(config.ownDeviceGrace) { it.copy(active = false) },
                LinkedStates.Fade(config.ownDeviceDeclinesKept) { null },
            )
        },
        onChange = { states ->
            _activeElsewhere.value = states.values.any { it.active }
            _declinedElsewhere.value = states.values.flatMap { it.declinedCalls }.toSet()
        },
    )

    override fun setActive(active: Boolean) =
        own.update { SystemPayload.OwnDeviceState(active, it?.declinedCalls.orEmpty()) }

    override fun setDeclined(rooms: Set<RoomId>) = own.update {
        val told = rooms.take(MAX_DECLINED_CALLS).toSet()
        if (it == null && told.isEmpty()) null else SystemPayload.OwnDeviceState(it?.active == true, told)
    }

    override suspend fun onOwnDeviceState(source: PeerId, state: SystemPayload.OwnDeviceState, sentAt: Instant) {
        if (source == ctx.localDeviceId || ctx.devices.getAccountIdForDevice(source) != ownAccount()) return
        // A phone in the user's hand takes care of its own alerts only.
        val counted = if (ctx.devices.getDeviceType(source) == DeviceType.DESKTOP) state else state.copy(active = false)
        heard.hear(source, sentAt) { counted }
    }

    // Its user left it, which counts at once; a call declined there stays declined.
    override suspend fun onOwnDeviceLogOff(source: PeerId, sentAt: Instant) =
        heard.hear(source, sentAt) { last -> last?.copy(active = false) }

    override fun runIn(scope: CoroutineScope): List<Job> = heard.runIn(scope) + teller.runIn(scope)

    /** Says nothing more to the other devices; called before this device logs off. */
    fun stopTelling() = teller.stop()

    private suspend fun ownDevices(): List<PeerId> =
        ctx.devices.getAllPeerDevicesForAccount(ownAccount(), Audience.USERS).filter { it != ctx.localDeviceId }

    private suspend fun ownAccount() = ctx.localIdentity.getLocalAccountId()
}
