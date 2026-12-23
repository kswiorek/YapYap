package org.yapyap.routing.own

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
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
 * and to a device as one of its links comes up or goes while another stays, since what was on its way may be lost. It
 * asks for no ACK and gets no relay copy, since a device without a link is not in use and gets the state once it has one.
 *
 * After a device's last link closed, that its user is active there holds for
 * [org.yapyap.routing.router.RouterConfig.ownDeviceGrace] more, so that a short interruption changes nothing. The calls
 * declined there hold for [org.yapyap.routing.router.RouterConfig.ownDeviceDeclinesKept], so that they are taken back
 * only by a device that is still there.
 */
internal class OwnDeviceService(
    private val ctx: RoutingContext,
    private val systemSender: SystemSender,
    private val pushWakes: PushWakes,
) : OwnDevices, OwnDeviceInbound, RouterService {
    /** [sentAt] is by the sender's clock, [heardAt] by this device's. */
    private class Heard(val state: SystemPayload.OwnDeviceState, val sentAt: Instant, val heardAt: Instant)

    private class Departure(val device: PeerId)

    /** What this device says; null until it has something to say, which a relay never has. */
    private val own = MutableStateFlow<SystemPayload.OwnDeviceState?>(null)

    /** What each own device said last, while it holds. Changed under [lock], with the two views of it. */
    private val heard = HashMap<PeerId, Heard>()
    private val lock = Mutex()

    /** The devices without a link whose word still holds, each with its latest departure. Under [lock]. */
    private val departed = HashMap<PeerId, Departure>()

    private val _activeElsewhere = MutableStateFlow(false)
    override val activeElsewhere: StateFlow<Boolean> = _activeElsewhere.asStateFlow()

    private val _declinedElsewhere = MutableStateFlow<Set<RoomId>>(emptySet())
    override val declinedElsewhere: StateFlow<Set<RoomId>> = _declinedElsewhere.asStateFlow()

    /** The devices to tell the state to; null for all of them. */
    private val due = Channel<PeerId?>(Channel.UNLIMITED)

    /** Every departure, to be followed up when its time has passed. */
    private val departures = Channel<Departure>(Channel.UNLIMITED)

    /** Tells the devices, until [stopTelling]. */
    private var telling: Job? = null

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
        val now = ctx.clock.now()
        changing {
            if (overtaken(source, sentAt, now)) return@changing
            heard[source] = Heard(counted, sentAt, now)
            // It may be handled only after the link it came over closed.
            if (ctx.peerLinks.linksOf(source).isEmpty()) departs(source) else departed -= source
        }
    }

    override suspend fun onOwnDeviceLogOff(source: PeerId, sentAt: Instant) {
        val now = ctx.clock.now()
        changing {
            val last = heard[source] ?: return@changing
            if (overtaken(source, sentAt, now)) return@changing
            // Its user left it, which counts at once; a call declined there stays declined.
            heard[source] = Heard(last.state.copy(active = false), sentAt, now)
            departs(source)
        }
    }

    /**
     * Tor and WebRTC deliver side by side, so an older packet may come soon after a newer one. Later than that it is the
     * sender's clock that went back. Under [lock].
     */
    private fun overtaken(source: PeerId, sentAt: Instant, now: Instant): Boolean {
        val last = heard[source] ?: return false
        return sentAt < last.sentAt && now - last.heardAt < ctx.routerConfig.value.ownDeviceReorderSpan
    }

    /** Has what [device] said forgotten in time, unless it is linked again; a later departure counts anew. Under [lock]. */
    private fun departs(device: PeerId) {
        if (device in heard) Departure(device).let {
            departed[device] = it
            departures.trySend(it)
        }
    }

    private suspend fun changing(change: () -> Unit) = lock.withLock {
        change()
        _activeElsewhere.value = heard.values.any { it.state.active }
        _declinedElsewhere.value = heard.values.flatMap { it.state.declinedCalls }.toSet()
    }

    override fun runIn(scope: CoroutineScope): List<Job> = listOf(
        scope.launch { own.filterNotNull().collect { due.trySend(null) } },
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            ctx.peerLinks.linkUps.collect { up ->
                changing { if (ctx.peerLinks.linksOf(up.peer).isNotEmpty()) departed -= up.peer }
                due.trySend(up.peer)
            }
        },
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            ctx.peerLinks.linkDowns.collect { peer ->
                changing { if (ctx.peerLinks.linksOf(peer).isEmpty()) departs(peer) }
                due.trySend(peer)
            }
        },
        scope.launch { for (departure in departures) launch { forget(departure) } },
        scope.launch { tellDevices() }.also { telling = it },
    )

    /**
     * Says nothing more to the other devices. Called before this device logs off: a link closing after that would
     * have it say once more that its user is active.
     */
    fun stopTelling() {
        telling?.cancel()
    }

    /** Forgets that the user is active on the device that left, and later the calls declined there. */
    private suspend fun forget(departure: Departure) {
        val device = departure.device
        val config = ctx.routerConfig.value
        delay(config.ownDeviceGrace)
        changing {
            val last = heard[device]
            if (last != null && isGone(departure)) {
                heard[device] = Heard(last.state.copy(active = false), last.sentAt, last.heardAt)
            }
        }
        delay(config.ownDeviceDeclinesKept - config.ownDeviceGrace)
        changing {
            if (isGone(departure)) {
                heard -= device
                departed -= device
            }
        }
    }

    /** Whether the device has not been linked again since [departure], nor left once more. Under [lock]. */
    private fun isGone(departure: Departure): Boolean =
        departed[departure.device] === departure && ctx.peerLinks.linksOf(departure.device).isEmpty()

    /** Passes what is [due] on to one coroutine per device, so that a slow link holds up no other device. */
    private suspend fun tellDevices() = coroutineScope {
        val tellers = HashMap<PeerId, Channel<Unit>>()
        for (peer in due) {
            if (own.value == null) continue
            val devices = guarded("Own devices not read") { ownDevices() }
            if (devices == null) {
                launch {
                    delay(ctx.routerConfig.value.ownDeviceRetryDelay)
                    due.trySend(peer)
                }
                continue
            }
            for (device in devices) {
                if (peer != null && peer != device || ctx.peerLinks.linksOf(device).isEmpty()) continue
                tellers.getOrPut(device) {
                    Channel<Unit>(Channel.CONFLATED).also { signals -> launch { tell(device, signals) } }
                }.trySend(Unit)
            }
        }
    }

    private suspend fun tell(device: PeerId, signals: Channel<Unit>) {
        for (signal in signals) {
            // A new state, or a link that came or went, is reason enough to try again at once.
            while (!told(device)) withTimeoutOrNull(ctx.routerConfig.value.ownDeviceRetryDelay) { signals.receive() }
        }
    }

    /** False when sending failed. Without a link there is nothing to do: the next one brings the state. */
    private suspend fun told(device: PeerId): Boolean {
        // Read as it is sent, so that no older state goes out after a newer one.
        val state = own.value ?: return true
        if (ctx.peerLinks.linksOf(device).isEmpty()) return true
        return guarded("Own device state not sent", device) { systemSender.sendOwnDeviceState(device, state) } != null
    }

    private suspend fun <T> guarded(failure: String, device: PeerId? = null, block: suspend () -> T): T? = guarded(
        LogComponent.ROUTER,
        LogEvent.OWN_DEVICE_STATE_SENT,
        failure,
        fields = device?.let { mapOf("device" to it) }.orEmpty(),
        level = LogLevel.WARN,
    ) { block() }

    private suspend fun ownDevices(): List<PeerId> =
        ctx.devices.getAllPeerDevicesForAccount(ownAccount(), Audience.USERS).filter { it != ctx.localDeviceId }

    private suspend fun ownAccount() = ctx.localIdentity.getLocalAccountId()
}
