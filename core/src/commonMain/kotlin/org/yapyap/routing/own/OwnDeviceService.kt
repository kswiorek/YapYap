package org.yapyap.routing.own

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.logging.LogLevel
import org.yapyap.logging.guarded
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.MAX_DECLINED_CALLS
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.SystemPayload
import org.yapyap.routing.outbound.SystemSender
import org.yapyap.routing.push.PushWakes
import org.yapyap.routing.router.Audience
import org.yapyap.routing.router.OwnDevices
import org.yapyap.routing.router.RouterService
import org.yapyap.routing.router.RoutingContext
import kotlin.time.Instant

/**
 * [OwnDevices] over one SYSTEM packet, sent to the account's own devices over their open links: when the state changes,
 * and to a device as its link comes up. It asks for no ACK and gets no relay copy, since a device without a link is not
 * in use and gets the state once it has one.
 */
internal class OwnDeviceService(
    private val ctx: RoutingContext,
    private val systemSender: SystemSender,
    private val pushWakes: PushWakes,
) : OwnDevices, OwnDeviceInbound, RouterService {
    private class Heard(val state: SystemPayload.OwnDeviceState, val sentAt: Instant)

    /** What this device says; null until it has something to say, which a relay never has. */
    private val own = MutableStateFlow<SystemPayload.OwnDeviceState?>(null)

    /** What each linked own device said last. Changed under [lock], with the two views of it. */
    private val heard = HashMap<PeerId, Heard>()
    private val lock = Mutex()

    private val _activeElsewhere = MutableStateFlow(false)
    override val activeElsewhere: StateFlow<Boolean> = _activeElsewhere.asStateFlow()

    private val _declinedElsewhere = MutableStateFlow<Set<RoomId>>(emptySet())
    override val declinedElsewhere: StateFlow<Set<RoomId>> = _declinedElsewhere.asStateFlow()

    override fun setActive(active: Boolean) =
        own.update { SystemPayload.OwnDeviceState(active, it?.declinedCalls.orEmpty()) }

    override fun setDeclined(rooms: Set<RoomId>) = own.update {
        val told = rooms.take(MAX_DECLINED_CALLS).toSet()
        if (it == null && told.isEmpty()) null else SystemPayload.OwnDeviceState(it?.active == true, told)
    }

    override fun wakePhones(messages: Collection<MessageId>) = pushWakes.messagesHandedOver(messages)

    override suspend fun onOwnDeviceState(source: PeerId, state: SystemPayload.OwnDeviceState, sentAt: Instant) {
        if (source == ctx.localDeviceId || ctx.devices.getAccountIdForDevice(source) != ownAccount()) return
        // A phone in the user's hand takes care of its own alerts only.
        val counted = if (ctx.devices.getDeviceType(source) == DeviceType.DESKTOP) state else state.copy(active = false)
        changing {
            // Tor and WebRTC deliver side by side, so an older state may come after a newer one.
            if (heard[source]?.let { sentAt < it.sentAt } != true) heard[source] = Heard(counted, sentAt)
        }
    }

    override suspend fun onOwnDeviceLogOff(source: PeerId) = changing { heard -= source }

    private suspend fun changing(change: () -> Unit) = lock.withLock {
        change()
        _activeElsewhere.value = heard.values.any { it.state.active }
        _declinedElsewhere.value = heard.values.flatMap { it.state.declinedCalls }.toSet()
    }

    override fun runIn(scope: CoroutineScope): List<Job> = listOf(
        scope.launch { own.filterNotNull().collect { state -> ownDevices().forEach { send(it, state) } } },
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            ctx.peerLinks.linkUps.collect { up -> own.value?.let { if (up.peer in ownDevices()) send(up.peer, it) } }
        },
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            ctx.peerLinks.linkDowns.collect { peer -> if (ctx.peerLinks.linksOf(peer).isEmpty()) onOwnDeviceLogOff(peer) }
        },
    )

    private suspend fun send(device: PeerId, state: SystemPayload.OwnDeviceState) {
        guarded(
            LogComponent.ROUTER,
            LogEvent.OWN_DEVICE_STATE_SENT,
            "Own device state not sent",
            fields = mapOf("device" to device),
            level = LogLevel.WARN,
        ) { systemSender.sendOwnDeviceState(device, state) }
    }

    private suspend fun ownDevices(): List<PeerId> =
        ctx.devices.getAllPeerDevicesForAccount(ownAccount(), Audience.USERS).filter { it != ctx.localDeviceId }

    private suspend fun ownAccount() = ctx.localIdentity.getLocalAccountId()
}
