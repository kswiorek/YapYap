package org.yapyap.routing.call

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.logging.LogLevel
import org.yapyap.logging.guarded
import org.yapyap.protocol.LocalSourceId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RemoteStreamId
import org.yapyap.protocol.envelopes.SourceKind
import org.yapyap.routing.link.LinkKeeper
import org.yapyap.routing.link.SessionOutcome
import org.yapyap.routing.router.CallAudioLevels
import org.yapyap.routing.router.CallHandle
import org.yapyap.routing.router.PeerConnectionState
import org.yapyap.routing.router.RouterService
import org.yapyap.routing.router.RoutingContext
import org.yapyap.transport.session.SessionPhase
import org.yapyap.transport.webrtc.types.WebRtcMediaKind
import org.yapyap.transport.webrtc.types.WebRtcRemoteStreamEvent

/**
 * Sends the call's local sources to the devices that should get them (docs/modules/av/design.md §7.3). The orchestrator
 * says which source goes to which participants, by handle ([setRoutes]); this keeps that applied on the WebRTC
 * sessions as they come and go: a device without a session gets one opened (explicit intent, through
 * [linkKeeper]'s `await`), a session that connects gets its sources attached, a device that drops out of the
 * routes gets them paused. Sources that go are paused on every session before others are attached: a platform's
 * recorder starts afresh only once nothing sends its microphone, so one that died comes back with the next.
 * A session that closes takes its senders with it, so its next one starts from nothing.
 *
 * Inbound, it tags each stream the transport receives with the sending device's handle ([inboundStreams]).
 * For the call view it reports how each device's session stands ([connections]) and, while sessions carry
 * media, their audio levels from statistics ([audioLevels]).
 */
internal class CallMediaRouter(
    private val ctx: RoutingContext,
    private val handles: CallHandles,
    private val linkKeeper: LinkKeeper,
) : RouterService {
    private val routes = MutableStateFlow<Map<LocalSourceId, Set<CallHandle>>>(emptyMap())

    private val inboundStreamsMutable =
        MutableStateFlow<Map<CallHandle, Map<RemoteStreamId, SourceKind>>>(emptyMap())

    /** Received streams by the sending device's handle; see [org.yapyap.routing.router.CallCarrier.inboundStreams]. */
    val inboundStreams: StateFlow<Map<CallHandle, Map<RemoteStreamId, SourceKind>>> =
        inboundStreamsMutable.asStateFlow()

    // Devices whose last session open for call media timed out or failed; a connect clears them.
    private val failed = MutableStateFlow<Set<PeerId>>(emptySet())

    private val connectionsMutable = MutableStateFlow<Map<CallHandle, PeerConnectionState>>(emptyMap())

    /** See [org.yapyap.routing.router.CallCarrier.connections]. */
    val connections: StateFlow<Map<CallHandle, PeerConnectionState>> = connectionsMutable.asStateFlow()

    private val audioLevelsMutable = MutableStateFlow(CallAudioLevels.NONE)

    /** See [org.yapyap.routing.router.CallCarrier.audioLevels]. */
    val audioLevels: StateFlow<CallAudioLevels> = audioLevelsMutable.asStateFlow()

    // Owned by the reconcile collector: the sources attached on each device's current session, and which
    // connection that is (WebRtcSessionState.connection).
    private val attached = mutableMapOf<PeerId, Set<LocalSourceId>>()
    private val attachedOn = mutableMapOf<PeerId, Long>()

    // Devices with a session open in flight, by their opening job.
    private val opening = mutableMapOf<PeerId, Job>()

    /** Replaces the routes: each source goes to the devices behind its handles and to no other device. */
    fun setRoutes(routes: Map<LocalSourceId, Set<CallHandle>>) {
        this.routes.value = routes
    }

    override fun runIn(scope: CoroutineScope): List<Job> = listOf(
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            // One reconcile at a time, never cancelled halfway (it tracks what it attached); the latest input wins.
            combine(routes, ctx.webRtcTransport.sessionStates) { routes, states ->
                routes to states.filterValues { it.phase == SessionPhase.CONNECTED }.mapValues { it.value.connection }
            }.conflate().collect { (routes, connected) -> reconcile(scope, routes, connected) }
        },
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            ctx.webRtcTransport.remoteStreamEvents.collect { onRemoteStream(it) }
        },
        scope.launch {
            combine(mediaHandles(), ctx.webRtcTransport.sessionStates, failed) { media, states, failed ->
                media.mapNotNull { handle ->
                    val device = handles.deviceOf(handle) ?: return@mapNotNull null
                    handle to when {
                        states[device]?.phase == SessionPhase.CONNECTED -> PeerConnectionState.CONNECTED
                        device in failed -> PeerConnectionState.FAILED
                        else -> PeerConnectionState.CONNECTING
                    }
                }.toMap()
            }.collect { connectionsMutable.value = it }
        },
        scope.launch {
            connectedMedia().collectLatest { connected ->
                if (connected.isEmpty()) {
                    audioLevelsMutable.value = CallAudioLevels.NONE
                    return@collectLatest
                }
                while (true) {
                    audioLevelsMutable.value = readLevels(connected)
                    delay(ctx.routerConfig.value.callStatsInterval)
                }
            }
        },
    )

    /** See [org.yapyap.routing.router.CallCarrier.inputLevel]. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun inputLevel(): Flow<Double> = connectedMedia().map { it.keys.firstOrNull() }.distinctUntilChanged()
        .flatMapLatest { device ->
            if (device == null) {
                emptyFlow()
            } else {
                flow {
                    while (true) {
                        readInputLevel(device)?.let { emit(it) }
                        delay(ctx.routerConfig.value.callInputLevelInterval)
                    }
                }
            }
        }

    /** The connected devices carrying call media, with their handles. */
    private fun connectedMedia() = combine(mediaHandles(), ctx.webRtcTransport.sessionStates) { media, states ->
        media.mapNotNull { handle ->
            handles.deviceOf(handle)?.takeIf { states[it]?.phase == SessionPhase.CONNECTED }?.let { it to handle }
        }.toMap()
    }.distinctUntilChanged()

    /** Our microphone's level on [device]'s session; null when it is not sent there or the read failed. */
    private suspend fun readInputLevel(device: PeerId): Double? = guarded(
        LogComponent.ROUTER,
        LogEvent.CALL_MEDIA_FAILED,
        "Reading the microphone level failed",
        fields = mapOf("device" to device),
        level = LogLevel.DEBUG,
    ) {
        ctx.webRtcTransport.stats(device)?.sources
            ?.firstOrNull { it.kind == WebRtcMediaKind.AUDIO && it.trackId == SourceKind.MIC.trackId }?.audioLevel
    }

    /** The handles call media goes to or comes from: the routes' targets and the senders of received streams. */
    private fun mediaHandles() = combine(routes, inboundStreams) { routes, inbound ->
        routes.values.flatten().toSet() + inbound.keys
    }.distinctUntilChanged()

    /** One statistics read per connected device: the loudest audio it sends us, and our loudest captured source. */
    private suspend fun readLevels(connected: Map<PeerId, CallHandle>): CallAudioLevels {
        var self = 0.0
        val byHandle = mutableMapOf<CallHandle, Double>()
        for ((device, handle) in connected) {
            val stats = guarded(
                LogComponent.ROUTER,
                LogEvent.CALL_MEDIA_FAILED,
                "Reading call statistics failed",
                fields = mapOf("device" to device),
                level = LogLevel.DEBUG,
            ) { ctx.webRtcTransport.stats(device) } ?: continue
            // A peer speaks through its microphone: a screen share's sound is not speech.
            val roles = inboundStreamsMutable.value[handle].orEmpty()
            stats.inbound.filter { it.kind == WebRtcMediaKind.AUDIO && roles[it.stream] != SourceKind.SCREEN_AUDIO }
                .mapNotNull { it.audioLevel }.maxOrNull()
                ?.let { byHandle[handle] = it }
            stats.sources.filter { it.kind == WebRtcMediaKind.AUDIO }.mapNotNull { it.audioLevel }.maxOrNull()
                ?.let { self = maxOf(self, it) }
        }
        return CallAudioLevels(self, byHandle)
    }

    private fun onRemoteStream(event: WebRtcRemoteStreamEvent) {
        val handle = handles.handleOf(event.peer)
        val role = (event as? WebRtcRemoteStreamEvent.Added)?.let {
            SourceKind.ofTrack(
                it.trackId,
                it.kind == WebRtcMediaKind.AUDIO
            ) ?: return ignore(it)
        }
        inboundStreamsMutable.update { byHandle ->
            val streams = byHandle[handle].orEmpty()
            val updated = if (role != null) streams + (event.stream to role) else streams - event.stream
            if (updated.isEmpty()) byHandle - handle else byHandle + (handle to updated)
        }
    }

    /** Video no role names is nobody's camera or screen: it is not offered to the call (§7.4). */
    private fun ignore(event: WebRtcRemoteStreamEvent.Added) {
        AppLog.debug(
            component = LogComponent.ROUTER,
            event = LogEvent.CALL_MEDIA_FAILED,
            message = "Received video with no known role ignored",
            fields = mapOf("device" to event.peer, "trackId" to event.trackId),
        )
    }

    private suspend fun reconcile(
        scope: CoroutineScope,
        routes: Map<LocalSourceId, Set<CallHandle>>,
        connectedOn: Map<PeerId, Long>,
    ) {
        val connected = connectedOn.keys
        val wanted = mutableMapOf<PeerId, MutableSet<LocalSourceId>>()
        for ((source, targets) in routes) {
            for (handle in targets) {
                val device = handles.deviceOf(handle) ?: continue
                wanted.getOrPut(device) { mutableSetOf() } += source
            }
        }
        // A session that is gone, or was replaced since (closed and reopened between two reads), took its senders along.
        attached.keys.retainAll { attachedOn[it] == connectedOn[it] }
        attachedOn.keys.retainAll(attached.keys)

        for ((device, sources) in attached.toMap()) {
            // A failed pause stays attached in our books, so the next reconcile tries again.
            val paused = (sources - wanted[device].orEmpty()).filter { send(device, it, attach = false) }
            attached[device] = sources - paused.toSet()
        }
        for ((device, sources) in wanted) {
            if (device !in connected) {
                open(scope, device)
                continue
            }
            val missing = sources - attached[device].orEmpty()
            for (source in missing) {
                if (send(device, source, attach = true)) {
                    attached[device] = attached[device].orEmpty() + source
                    attachedOn[device] = connectedOn.getValue(device)
                }
            }
        }
        attached.values.removeAll { it.isEmpty() }
        for (device in opening.keys - wanted.keys) opening.remove(device)?.cancel()
        failed.update { it.intersect(wanted.keys) - connected }
    }

    /** Keeps opening [device]'s session while it is wanted; its connection re-runs the reconcile. */
    private fun open(scope: CoroutineScope, device: PeerId) {
        if (opening[device]?.isActive == true) return
        opening[device] = scope.launch {
            while (true) {
                val config = ctx.routerConfig.value
                val outcome = guarded(
                    LogComponent.ROUTER,
                    LogEvent.CALL_MEDIA_FAILED,
                    "Opening a session for call media failed",
                    fields = mapOf("device" to device),
                    level = LogLevel.WARN,
                ) { linkKeeper.await(device, config.sessionAwaitTimeout) }
                if (outcome == SessionOutcome.Connected) {
                    failed.update { it - device }
                    return@launch
                }
                failed.update { it + device }
                delay(config.webRtcRetryDelay)
            }
        }
    }

    /** Attaches or pauses [source] on [device]'s session; false when it failed (the next reconcile retries). */
    private suspend fun send(device: PeerId, source: LocalSourceId, attach: Boolean): Boolean =
        guarded(
            LogComponent.ROUTER,
            LogEvent.CALL_MEDIA_FAILED,
            if (attach) "Attaching call media failed" else "Pausing call media failed",
            fields = mapOf("device" to device, "source" to source.value),
            level = LogLevel.WARN,
        ) {
            if (attach) ctx.webRtcTransport.attachTrack(device, source) else ctx.webRtcTransport.detachTrack(device, source)
            AppLog.debug(
                component = LogComponent.ROUTER,
                event = LogEvent.CALL_MEDIA_ATTACHED,
                message = if (attach) "Call media attached" else "Call media paused",
                fields = mapOf("device" to device, "source" to source.value),
            )
            true
        } ?: false
}
