package org.yapyap.routing.call

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.logging.LogLevel
import org.yapyap.logging.guarded
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.LocalSourceId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RemoteStreamId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.CallPresenceState
import org.yapyap.protocol.envelopes.SourceKind
import org.yapyap.protocol.envelopes.SystemPayload
import org.yapyap.routing.call.port.CallPresenceSnapshotProvider
import org.yapyap.routing.link.PeerLinkUp
import org.yapyap.routing.outbound.SystemSender
import org.yapyap.routing.push.PushWakes
import org.yapyap.routing.router.Audience
import org.yapyap.routing.router.CallAudioLevels
import org.yapyap.routing.router.CallCarrier
import org.yapyap.routing.router.CallHandle
import org.yapyap.routing.router.CallInbound
import org.yapyap.routing.router.PeerConnectionState
import org.yapyap.routing.router.RouterLifecycle
import org.yapyap.routing.router.RouterService
import org.yapyap.routing.router.RoutingContext
import kotlin.time.Duration
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * The router's call service (docs/modules/av/design.md §4.2–§4.3). Today it carries call presence: fanned
 * out per account to every device with an open link, received per sending device under an opaque
 * [CallHandle], and re-sent to a device when its link comes up so a late arrival sees the call at
 * once. Media goes through [media], which resolves each handle to its device.
 */
internal class CallPresenceService(
    private val ctx: RoutingContext,
    private val lifecycle: RouterLifecycle,
    private val systemSender: SystemSender,
    private val snapshots: CallPresenceSnapshotProvider,
    private val handles: CallHandles,
    private val media: CallMediaRouter,
    private val pushWakes: PushWakes,
) : CallCarrier, CallPresenceInbound, RouterService {
    private val inboundMutable = MutableSharedFlow<CallInbound>(extraBufferCapacity = 64)

    /** What each device last said of each call; both transports' inbound paths write it. */
    private val lastStates = MutableStateFlow<Map<Pair<PeerId, RoomId>, CallPresenceState>>(emptyMap())

    /**
     * The devices whose last presence said that they read video limits; the others get theirs without, as an older version
     * refuses it whole. A limit matters only to a device whose video we watch, and we know of that video by its presence.
     */
    private val limitReaders = MutableStateFlow<Set<PeerId>>(emptySet())

    /**
     * Our call that rings for others until [until] on [devices], and who has [confirmed] knowing of it. A link that
     * looks open may be dead, so its presence is sent with an ACK asked for until the device gave one; [asked] holds
     * those packets by id.
     */
    private data class Ringing(
        val roomId: RoomId,
        val devices: Set<PeerId>,
        val until: Instant,
        val asked: Map<Uuid, PeerId> = emptyMap(),
        val confirmed: Set<PeerId> = emptySet(),
    )

    private val ringing = MutableStateFlow<Ringing?>(null)

    override val inbound: SharedFlow<CallInbound> = inboundMutable.asSharedFlow()

    override suspend fun sendPresence(
        targets: Collection<AccountId>,
        presence: SystemPayload.CallPresence,
        ringingFor: Duration?,
    ) {
        lifecycle.requireStarted("sending call presence")
        val devices = ctx.devices.getAllPeerDevicesForAccounts(targets, Audience.USERS)
            .filter { it != ctx.localDeviceId }
            .distinct()
        // A device without a link is skipped below; a woken one gets the snapshot when its link comes up.
        if (ringingFor != null) {
            ringing.value = Ringing(presence.roomId, devices.toSet(), ctx.clock.now() + ringingFor)
            pushWakes.callRinging(devices, ringingFor)
        }
        if (presence.state == CallPresenceState.LEFT) {
            ringing.value = null
            pushWakes.callEnded(devices)
        }
        coroutineScope {
            devices.map { device ->
                async {
                    // Per-device isolation: one device's failure neither reaches the caller nor cancels the others.
                    guarded(
                        LogComponent.ROUTER,
                        LogEvent.CALL_PRESENCE_SENT,
                        "Call presence dispatch to device failed",
                        fields = mapOf("device" to device, "roomId" to presence.roomId),
                        level = LogLevel.WARN,
                    ) { send(device, presence) }
                }
            }.awaitAll()
        }
    }

    /** Sends [presence] to [device], asking for an ACK while our call rings there and the device has not given one. */
    private suspend fun send(device: PeerId, presence: SystemPayload.CallPresence) {
        val call = ringing.value?.takeIf {
            it.roomId == presence.roomId && device in it.devices && device !in it.confirmed && ctx.clock.now() < it.until
        }
        val confirmAs = call?.let { Uuid.random() }
        if (confirmAs != null) ringing.update { it?.copy(asked = it.asked + (confirmAs to device)) }
        val readable = if (device in limitReaders.value) presence else presence.copy(receiving = null)
        systemSender.sendCallPresence(device, readable, confirmAs)
    }

    override suspend fun onAck(source: PeerId, packetId: Uuid) {
        val call = ringing.value?.takeIf { it.asked[packetId] == source && source !in it.confirmed } ?: return
        ringing.update { it?.copy(confirmed = it.confirmed + source) }
        val account = ctx.devices.getAccountIdForDevice(source) ?: return
        inboundMutable.emit(CallInbound.RingReceived(account, handles.handleOf(source), call.roomId))
    }

    override fun setOutgoingMedia(routes: Map<LocalSourceId, Set<CallHandle>>) = media.setRoutes(routes)

    override val inboundStreams: StateFlow<Map<CallHandle, Map<RemoteStreamId, SourceKind>>> get() = media.inboundStreams

    override val connections: StateFlow<Map<CallHandle, PeerConnectionState>> get() = media.connections

    override val audioLevels: StateFlow<CallAudioLevels> get() = media.audioLevels

    override fun inputLevel(): Flow<Double> = media.inputLevel()

    override suspend fun onCallPresence(source: PeerId, presence: SystemPayload.CallPresence) {
        val account = ctx.devices.getAccountIdForDevice(source) ?: return
        limitReaders.update { if (presence.readsLimits) it + source else it - source }
        // Repeated every few seconds for as long as the call lasts, so only a change counts as traffic.
        val call = source to presence.roomId
        if (lastStates.getAndUpdate { it + (call to presence.state) }[call] != presence.state) ctx.userTraffic.mark()
        inboundMutable.emit(
            CallInbound.Presence(
                account = account,
                handle = handles.handleOf(source),
                device = source,
                presence = presence,
                receivedAt = ctx.clock.now(),
            ),
        )
    }

    override suspend fun onLogOff(source: PeerId) {
        lastStates.update { states -> states.filterKeys { (device, _) -> device != source } }
        val handle: CallHandle = handles.existingHandleOf(source) ?: return
        val account = ctx.devices.getAccountIdForDevice(source) ?: return
        inboundMutable.emit(CallInbound.LoggedOff(account, handle))
    }

    override fun runIn(scope: CoroutineScope): List<Job> = media.runIn(scope) + listOf(
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            ctx.peerLinks.linkUps.collect { up ->
                guarded(
                    LogComponent.ROUTER,
                    LogEvent.CALL_PRESENCE_SENT,
                    "Call presence snapshot to a new link failed",
                    fields = mapOf("device" to up.peer),
                    level = LogLevel.WARN,
                ) { sendSnapshotTo(up) }
            }
        },
    )

    /** Sends the current snapshot of the peer's account over the link that just came up. */
    private suspend fun sendSnapshotTo(up: PeerLinkUp) {
        val account = ctx.devices.getAccountIdForDevice(up.peer) ?: return
        for (presence in snapshots.callPresenceFor(account)) {
            send(up.peer, presence)
        }
    }
}
