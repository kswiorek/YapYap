package org.yapyap.orchestrator.runtime.call

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.yapyap.crypto.identity.LocalIdentity
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.media.AudioOptions
import org.yapyap.media.CallMedia
import org.yapyap.media.MediaDeviceId
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.fold.room.RoomStateChange
import org.yapyap.orchestrator.store.RoomRepository
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.LocalSourceId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RemoteStreamId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.envelopes.CallChange
import org.yapyap.protocol.envelopes.CallFlags
import org.yapyap.protocol.envelopes.CallPresenceState
import org.yapyap.protocol.envelopes.CallWatch
import org.yapyap.protocol.envelopes.MediaRole
import org.yapyap.protocol.envelopes.WatchedSource
import org.yapyap.routing.router.CallAudioLevels
import org.yapyap.routing.router.CallCarrier
import org.yapyap.routing.router.CallConnection
import org.yapyap.routing.router.CallHandle
import org.yapyap.routing.router.CallInbound
import kotlin.concurrent.Volatile
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Call presence state (docs/av/design.md §4–§5, §7.2). Remote participants are kept per room and keyed by
 * `(account, handle)`, so an account may be in a call from several devices; this device's own place lives in
 * [LocalCallState], which the router's link-up snapshot reads too. Everything is in memory: presence is live
 * and rebuilt from announcements after a restart.
 *
 * A one-second tick expires silent participants (~2.5x their announced cadence) and ends ringing windows;
 * every change also recomputes the public views at once.
 *
 * Media (§12.4): joining opens the microphone through [media] and the router sends it to every other device in
 * the call ([CallCarrier.setOutgoingMedia], recomputed with the views); mute and push-to-talk turn the microphone
 * off, and leaving closes it. A device with no microphone joins listen-only. Received audio plays only from
 * devices in our call, never while deafened, and not from accounts or devices the user muted here; each stream
 * is switched as it arrives ([CallCarrier.inboundStreams]) and whenever the state changes.
 */
internal class DefaultCallService(
    private val carrier: CallCarrier,
    private val media: CallMedia,
    private val log: CallLog,
    private val localCall: LocalCallState,
    private val roomRepository: RoomRepository,
    private val roomChanges: Flow<RoomStateChange>,
    private val localIdentity: LocalIdentity,
    private val config: StateFlow<OrchestratorConfig>,
    private val clock: Clock,
) : CallService {

    /** One device of another account in a room's call, or one of our own account's other devices. */
    private data class Remote(
        val account: AccountId,
        val device: PeerId,
        val joinedAt: Instant,
        val flags: CallFlags,
        val watching: List<CallWatch>,
        val expiresAt: Instant,
    )

    // Serializes joining, leaving and changing our own flags; never held while [mutex] is wanted by a sender.
    private val ownMutex = Mutex()

    // Guarded by [mutex]: remote participants per room by handle, each room's type, declined rooms.
    private val mutex = Mutex()
    private val remotes = mutableMapOf<RoomId, MutableMap<CallHandle, Remote>>()
    private val roomTypes = mutableMapOf<RoomId, RoomType>()
    private val declined = mutableSetOf<RoomId>()
    private var selfMuted = false
    private var selfDeafened = false
    private var transmitting = true

    // Local mute per account (device null) and per device; a device's entry wins over its account's.
    private val userMuted = mutableMapOf<Pair<AccountId, PeerId?>, Boolean>()

    // Whether each received audio stream was last switched on, so only changes reach [media].
    private val streamsEnabled = mutableMapOf<RemoteStreamId, Boolean>()

    // The microphone's processing for the next join; guarded by [ownMutex].
    private var inputOptions = AudioOptions()

    // The current call's microphone; written under [ownMutex], read by [publish].
    @Volatile
    private var mic: LocalSourceId? = null

    private val callsFlow = MutableStateFlow<Map<RoomId, RoomCall>>(emptyMap())
    override val calls: StateFlow<Map<RoomId, RoomCall>> = callsFlow.asStateFlow()

    private val currentFlow = MutableStateFlow<CurrentCall?>(null)
    override val current: StateFlow<CurrentCall?> = currentFlow.asStateFlow()

    private val audioLevelsFlow = MutableStateFlow(AudioLevels.NONE)
    override val audioLevels: StateFlow<AudioLevels> = audioLevelsFlow.asStateFlow()

    private val ringingFlow = MutableStateFlow<Set<RoomId>>(emptySet())
    override val ringing: StateFlow<Set<RoomId>> = ringingFlow.asStateFlow()

    private var scope: CoroutineScope? = null
    private var jobs: List<Job> = emptyList()
    private var refreshJob: Job? = null

    fun start(scope: CoroutineScope) {
        this.scope = scope
        jobs = listOf(
            scope.launch { carrier.inbound.collect { guarded("call presence") { onInbound(it) } } },
            scope.launch { roomChanges.collect { guarded("room change") { onRoomChange(it) } } },
            scope.launch { carrier.inboundStreams.collect { guarded("call streams") { publish() } } },
            scope.launch { carrier.connections.collect { guarded("call connections") { publish() } } },
            scope.launch { carrier.audioLevels.collect { guarded("call levels") { publishLevels(it) } } },
            scope.launch {
                while (true) {
                    delay(TICK)
                    guarded("call tick") { mutex.withLock { expireLocked(clock.now()) }; publish() }
                }
            },
        )
    }

    /** Leaves the current call (best effort: peers expire us anyway) and forgets every call. */
    suspend fun stop() {
        guarded("leave on stop") { leave() }
        jobs.forEach { it.cancel() }
        jobs = emptyList()
        scope = null
        mutex.withLock {
            remotes.clear()
            roomTypes.clear()
            declined.clear()
            streamsEnabled.clear()
        }
        callsFlow.value = emptyMap()
        currentFlow.value = null
        audioLevelsFlow.value = AudioLevels.NONE
        ringingFlow.value = emptySet()
    }

    override suspend fun join(roomId: RoomId): JoinResult {
        val room = roomRepository.roomOf(roomId)
        if (room == null || room.type !in CALL_ROOM_TYPES) return JoinResult.Refused(JoinRefusal.ROOM_GONE)
        val local = localIdentity.getLocalAccountId()
        if (roomRepository.memberRowOf(roomId, local)?.status != RoomMemberStatus.ACTIVE) {
            return JoinResult.Refused(JoinRefusal.NOT_MEMBER)
        }
        ownMutex.withLock {
            val existing = localCall.own.value
            if (existing?.roomId == roomId) return JoinResult.Joined
            if (existing != null) leaveLocked()

            val (own, first) = mutex.withLock {
                roomTypes[roomId] = room.type
                OwnCall(roomId = roomId, joinedAt = clock.now(), flags = selfFlagsLocked(), watching = emptyList()) to
                        remotes[roomId].isNullOrEmpty()
            }
            localCall.set(own)
            AppLog.info(LogComponent.CALLS, LogEvent.CALL_JOINED, "Joined call", mapOf("roomId" to roomId))
            mic = media.openMic(inputOptions)
            applyFlags(own.flags)
            announce(own, CallPresenceState.JOINED)
            guarded("call log") { log.write(roomId, CallChange.JOINED, boundary = first) }
            refreshJob = scope?.launch { refresh(roomId) }
        }
        publish()
        return JoinResult.Joined
    }

    override suspend fun leave() {
        ownMutex.withLock { leaveLocked() }
        publish()
    }

    /** Leaves the current call; [logged] is false once we are no longer a member and may not write in the room. */
    private suspend fun leaveLocked(logged: Boolean = true) {
        val own = localCall.own.value ?: return
        localCall.set(null)
        carrier.setOutgoingMedia(emptyMap())
        mic?.let { media.closeSource(it) }
        mic = null
        refreshJob?.cancel()
        refreshJob = null
        AppLog.info(LogComponent.CALLS, LogEvent.CALL_LEFT, "Left call", mapOf("roomId" to own.roomId))
        announce(own, CallPresenceState.LEFT)
        if (logged) {
            val last = mutex.withLock { remotes[own.roomId].isNullOrEmpty() }
            guarded("call log") { log.write(own.roomId, CallChange.LEFT, boundary = last) }
        }
    }

    override suspend fun decline(roomId: RoomId) {
        mutex.withLock { if (roomId in ringingFlow.value) declined += roomId }
        publish()
    }

    override suspend fun setMuted(muted: Boolean) {
        mutex.withLock { selfMuted = muted }
        updateOwnFlags()
    }

    override suspend fun setDeafened(deafened: Boolean) {
        mutex.withLock { selfDeafened = deafened }
        updateOwnFlags()
    }

    override suspend fun setTransmitting(on: Boolean) {
        mutex.withLock { transmitting = on }
        ownMutex.withLock { localCall.own.value?.let { applyFlags(it.flags) } }
        publish()
    }

    override suspend fun setUserMuted(account: AccountId, muted: Boolean, device: PeerId?) {
        mutex.withLock { userMuted[account to device] = muted }
        publish()
    }

    override suspend fun setInput(device: MediaDeviceId?, audio: AudioOptions) {
        media.setCaptureDevice(device)
        ownMutex.withLock {
            if (audio == inputOptions) return@withLock
            inputOptions = audio
            val own = localCall.own.value ?: return@withLock
            // Processing is fixed when a microphone opens: the open one reopens, and [publish] routes it anew.
            mic?.let { media.closeSource(it) }
            mic = media.openMic(audio)
            applyFlags(own.flags)
        }
        publish()
    }

    private suspend fun updateOwnFlags() {
        ownMutex.withLock {
            val own = localCall.own.value ?: return@withLock
            val updated = own.copy(flags = mutex.withLock { selfFlagsLocked() })
            if (updated != own) {
                localCall.set(updated)
                applyFlags(updated.flags)
                announce(updated, CallPresenceState.JOINED)
            }
        }
        publish()
    }

    /** Mute and push-to-talk turn our microphone off. Under [ownMutex], while in a call. */
    private suspend fun applyFlags(flags: CallFlags) {
        val source = mic ?: return
        val on = !flags.muted && mutex.withLock { transmitting }
        media.setSourceEnabled(source, enabled = on)
    }

    private fun selfFlagsLocked(): CallFlags = CallFlags(muted = selfMuted || selfDeafened, deafened = selfDeafened)

    /** Re-announces our presence while we stay in [roomId]'s call, so receivers do not expire us. */
    private suspend fun refresh(roomId: RoomId) {
        while (true) {
            delay(config.value.callPresenceInterval)
            val own = localCall.own.value?.takeIf { it.roomId == roomId } ?: return
            announce(own, CallPresenceState.JOINED)
        }
    }

    /** Sends [own] as [state] to the room's members, our own account's other devices included. */
    private suspend fun announce(own: OwnCall, state: CallPresenceState) {
        val members = roomRepository.membersOfRoom(own.roomId)
        if (members.isEmpty()) return
        try {
            carrier.sendPresence(members, localCall.presenceOf(own, state))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.warn(
                LogComponent.CALLS,
                LogEvent.CALL_PRESENCE_SEND_FAILED,
                "Call presence not sent",
                mapOf("roomId" to own.roomId, "error" to e.toString()),
            )
        }
    }

    private suspend fun onInbound(event: CallInbound) {
        when (event) {
            is CallInbound.LoggedOff -> mutex.withLock { remotes.values.forEach { it.remove(event.handle) } }
            is CallInbound.Presence -> onPresence(event)
        }
        publish()
    }

    private suspend fun onPresence(event: CallInbound.Presence) {
        val presence = event.presence
        val roomId = presence.roomId
        if (presence.state == CallPresenceState.LEFT) {
            mutex.withLock { remotes[roomId]?.remove(event.handle) }
            return
        }
        // Authorization is ours (§4.3): only an active member of a room that holds calls is in its call.
        val room = roomRepository.roomOf(roomId)
        val member = roomRepository.memberRowOf(roomId, event.account)?.status == RoomMemberStatus.ACTIVE
        if (room == null || room.type !in CALL_ROOM_TYPES || !member) {
            AppLog.debug(
                LogComponent.CALLS,
                LogEvent.CALL_PRESENCE_DROPPED,
                "Call presence from a non-member dropped",
                mapOf("roomId" to roomId, "account" to event.account),
            )
            mutex.withLock { remotes[roomId]?.remove(event.handle) }
            return
        }
        val remote = Remote(
            account = event.account,
            device = event.device,
            joinedAt = event.receivedAt - presence.joinedAgoMillis.milliseconds,
            flags = presence.flags,
            watching = presence.watching,
            expiresAt = event.receivedAt + presence.intervalMillis.milliseconds * EXPIRY_FACTOR,
        )
        mutex.withLock {
            roomTypes[roomId] = room.type
            // One device is in one call: a join here moves it out of any other room's call.
            remotes.forEach { (otherRoom, byHandle) -> if (otherRoom != roomId) byHandle.remove(event.handle) }
            remotes.getOrPut(roomId) { mutableMapOf() }[event.handle] = remote
        }
        enforceSingleDevice(event.account, remote)
    }

    /**
     * Single device per call (§7.2): another device of our account that joined more recently than this one
     * takes over, so this one leaves. Presence reaches our own devices, so no packet is needed.
     */
    private suspend fun enforceSingleDevice(account: AccountId, remote: Remote) {
        if (!config.value.singleDevicePerCall) return
        val own = localCall.own.value ?: return
        if (account != localIdentity.getLocalAccountId() || remote.joinedAt <= own.joinedAt) return
        leave()
    }

    private suspend fun onRoomChange(change: RoomStateChange) {
        if (change !is RoomStateChange.MemberRemoved) return
        mutex.withLock {
            remotes[change.roomId]?.entries?.removeAll { it.value.account == change.accountId }
        }
        val own = localCall.own.value
        if (own?.roomId == change.roomId && change.accountId == localIdentity.getLocalAccountId()) {
            ownMutex.withLock { leaveLocked(logged = false) }
        }
        publish()
    }

    private fun expireLocked(now: Instant) {
        remotes.values.forEach { byHandle -> byHandle.entries.removeAll { it.value.expiresAt <= now } }
        remotes.entries.removeAll { it.value.isEmpty() }
    }

    /** Recomputes [calls], [current] and [ringing] from the state. */
    private suspend fun publish() {
        val local = localIdentity.getLocalAccountId()
        val own = localCall.own.value
        val now = clock.now()
        mutex.withLock {
            expireLocked(now)
            val rooms = remotes.keys + listOfNotNull(own?.roomId)
            val calls = rooms.associateWith { roomId -> roomCallLocked(roomId, local, own) }
            declined.retainAll(calls.keys)
            val ringWindow = config.value.callRingWindow
            val ringing = calls.values.filter { call ->
                roomTypes[call.roomId] == RoomType.TEXT_CHANNEL &&
                        call.roomId !in declined &&
                        call.participants.none { it.account == local } &&
                        call.participants.all { now - it.joinedAt < ringWindow }
            }.map { it.roomId }.toSet()
            callsFlow.value = calls
            ringingFlow.value = ringing
            currentFlow.value = own?.let {
                CurrentCall(
                    it.roomId,
                    SelfCallState(muted = it.flags.muted, deafened = it.flags.deafened, transmitting = transmitting),
                    peersLocked(it.roomId),
                )
            }
            if (own == null) audioLevelsFlow.value = AudioLevels.NONE
            // Our microphone goes to every other device in our call; with no call or no mic, nothing is sent.
            val source = mic
            val targets = own?.let { remotes[it.roomId]?.keys?.toSet() }.orEmpty()
            carrier.setOutgoingMedia(if (source != null && targets.isNotEmpty()) mapOf(source to targets) else emptyMap())
            switchStreamsLocked(own)
        }
    }

    /** The other devices in [roomId]'s call, with how their media connects and what they send us. */
    private fun peersLocked(roomId: RoomId): List<CallPeer> {
        val connections = carrier.connections.value
        val inbound = carrier.inboundStreams.value
        return remotes[roomId].orEmpty().entries.sortedBy { it.value.joinedAt }.map { (handle, remote) ->
            CallPeer(
                account = remote.account,
                device = remote.device,
                connection = connections[handle]?.toPublic() ?: PeerConnectionState.CONNECTING,
                streams = inbound[handle].orEmpty().entries.associate { (stream, role) -> role.kind to stream },
            )
        }
    }

    /** Hands [levels] up keyed by the peers' device ids, for the devices in our call only. */
    private suspend fun publishLevels(levels: CallAudioLevels) {
        val own = localCall.own.value
        audioLevelsFlow.value = if (own == null) {
            AudioLevels.NONE
        } else {
            val inCall = mutex.withLock { remotes[own.roomId].orEmpty().toMap() }
            AudioLevels(
                self = levels.self.toFloat(),
                peers = levels.byHandle.mapNotNull { (handle, level) ->
                    inCall[handle]?.let { it.device to level.toFloat() }
                }.toMap(),
            )
        }
    }

    /** Switches each received audio stream on when it comes from a device in our call that is heard here. */
    private fun switchStreamsLocked(own: OwnCall?) {
        val inCall = own?.takeUnless { it.flags.deafened }?.let { remotes[it.roomId] }.orEmpty()
        val wanted = carrier.inboundStreams.value.flatMap { (handle, streams) ->
            val remote = inCall[handle]
            val heard = remote != null && !userMutedLocked(remote)
            streams.filterValues { it == MediaRole.MIC }.keys.map { it to heard }
        }.toMap()
        for ((stream, on) in wanted) {
            if (streamsEnabled[stream] != on) media.setStreamEnabled(stream, on)
        }
        streamsEnabled.clear()
        streamsEnabled.putAll(wanted)
    }

    private fun userMutedLocked(remote: Remote): Boolean =
        userMuted[remote.account to remote.device] ?: userMuted[remote.account to null] ?: false

    private fun roomCallLocked(roomId: RoomId, local: AccountId, own: OwnCall?): RoomCall {
        val devices = remotes[roomId].orEmpty().values.map { Device(it.account, it.joinedAt, it.flags, it.watching) } +
                listOfNotNull(own?.takeIf { it.roomId == roomId }
                    ?.let { Device(local, it.joinedAt, it.flags, it.watching) })
        val participants = devices.groupBy { it.account }.map { (account, ofAccount) ->
            CallParticipant(
                account = account,
                joinedAt = ofAccount.minOf { it.joinedAt },
                muted = ofAccount.all { it.flags.muted },
                deafened = ofAccount.all { it.flags.deafened },
                camera = ofAccount.any { it.flags.camera },
                streaming = ofAccount.any { it.flags.streaming },
                watchers = watchersOf(account, devices),
            )
        }.sortedBy { it.joinedAt }
        return RoomCall(roomId = roomId, participants = participants, since = participants.minOf { it.joinedAt })
    }

    /** A device in a call, ours or another's, before merging per account. */
    private data class Device(
        val account: AccountId,
        val joinedAt: Instant,
        val flags: CallFlags,
        val watching: List<CallWatch>
    )

    private fun watchersOf(account: AccountId, devices: List<Device>): Map<SourceKind, Set<AccountId>> =
        WatchedSource.entries.associate { source ->
            source.kind to devices.filter { device ->
                device.watching.any { it.account == account && source in it.sources }
            }.map { it.account }.toSet()
        }.filterValues { it.isNotEmpty() }

    private suspend fun guarded(what: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.warn(
                LogComponent.CALLS,
                LogEvent.CALL_HANDLING_FAILED,
                "Failed to handle $what",
                mapOf("error" to e.toString())
            )
        }
    }

    private companion object {
        val TICK: Duration = 1.seconds
        const val EXPIRY_FACTOR = 2.5
        val CALL_ROOM_TYPES = setOf(RoomType.TEXT_CHANNEL, RoomType.VOICE_CHANNEL)
        fun CallConnection.toPublic(): PeerConnectionState = when (this) {
            CallConnection.CONNECTING -> PeerConnectionState.CONNECTING
            CallConnection.CONNECTED -> PeerConnectionState.CONNECTED
            CallConnection.FAILED -> PeerConnectionState.FAILED
        }

        val MediaRole.kind: SourceKind
            get() = when (this) {
                MediaRole.MIC -> SourceKind.MIC
                MediaRole.CAMERA -> SourceKind.CAMERA
                MediaRole.SCREEN -> SourceKind.SCREEN
            }

        val WatchedSource.kind: SourceKind
            get() = when (this) {
                WatchedSource.CAMERA -> SourceKind.CAMERA
                WatchedSource.SCREEN -> SourceKind.SCREEN
            }
    }
}
