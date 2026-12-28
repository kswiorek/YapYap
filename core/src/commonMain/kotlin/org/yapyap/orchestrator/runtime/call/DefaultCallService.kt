package org.yapyap.orchestrator.runtime.call

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.yapyap.crypto.identity.LocalIdentity
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.logging.LogLevel
import org.yapyap.logging.guarded
import org.yapyap.media.AudioOptions
import org.yapyap.media.Bitrate
import org.yapyap.media.CallMedia
import org.yapyap.media.MediaDeviceId
import org.yapyap.media.VideoFormat
import org.yapyap.media.VideoLimit
import org.yapyap.media.VideoSize
import org.yapyap.media.VoiceGate
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.dag.DagException
import org.yapyap.orchestrator.fold.room.RoomEventProjector
import org.yapyap.orchestrator.fold.room.RoomStateChange
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.room.RINGING_ROOM_TYPES
import org.yapyap.orchestrator.space.SpaceViewReader
import org.yapyap.orchestrator.store.Room
import org.yapyap.orchestrator.store.RoomRepository
import org.yapyap.protocol.AccessBit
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
import org.yapyap.protocol.envelopes.CallVideoLimit
import org.yapyap.protocol.envelopes.CallWatch
import org.yapyap.protocol.envelopes.SourceKind
import org.yapyap.protocol.envelopes.WatchedSource
import org.yapyap.routing.router.CallAudioLevels
import org.yapyap.routing.router.CallCarrier
import org.yapyap.routing.router.CallHandle
import org.yapyap.routing.router.CallInbound
import org.yapyap.routing.router.OwnDevices
import org.yapyap.routing.router.PeerConnectionState
import kotlin.concurrent.Volatile
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

/**
 * Call presence state (docs/modules/av/design.md §4–§5, §7.2). Remote participants are kept per room and keyed by
 * `(account, handle)`, so an account may be in a call from several devices; this device's own place lives in
 * [LocalCallState], which the router's link-up snapshot reads too. Everything is in memory: presence is live
 * and rebuilt from announcements after a restart.
 *
 * A one-second tick ([OrchestratorConfig.callExpiryTick]) expires silent participants
 * ([OrchestratorConfig.callPresenceExpiryFactor] times their announced
 * cadence) and ends ringing windows; a presence refresh ticker re-announces this device's presence while it
 * stays in a call; every change also recomputes the public views at once.
 *
 * The presence and room-change collectors are shared by every room, so nothing slow runs on them: a takeover
 * or a membership removal only posts a [LeaveIntent], which [superviseLeaves] executes — a leave fans out
 * over the network and appends to the call log. [ownMutex] is held across those slow parts of a transition
 * (the native microphone open, the presence and call-log fanouts, the DAG append), so a mute or
 * push-to-talk issued at the same moment waits for them; the transitions are human-paced, and the lock buys
 * total ordering of this device's place in the call.
 *
 * Media (§12.4): joining opens the microphone through [media] and the router sends it to every other device in
 * the call ([CallCarrier.setOutgoingMedia], recomputed with the views); mute and the voice gate (or push-to-talk) turn
 * the microphone off, and leaving closes it. Under a voice gate, a listener on [CallMedia.voiceActivity] reports
 * when speech is heard, so the microphone sends only then. A device with no microphone joins listen-only, and one
 * whose microphone ends by itself goes on with another, or listen-only without one. A published camera or screen goes
 * only to the devices whose presence watches it from our account, held to what that presence takes of a video (§9), and
 * the call closes it on unpublish or leave. Our own presence asks the others the same way for what [setReceiveLimit] says.
 * Received audio plays only from devices in our call, never while deafened, and not from accounts or devices the
 * user muted here, nor from accounts without WRITE (SPEAK) in the room, and our own microphone stays muted
 * without it (I15); a received camera or screen shows only while we watch it. Each stream is switched as it
 * arrives ([CallCarrier.inboundStreams]) and whenever the state changes.
 */
internal class DefaultCallService(
    private val callCarrier: CallCarrier,
    private val ownDevices: OwnDevices,
    private val media: CallMedia,
    private val log: CallLog,
    private val localCallState: LocalCallState,
    private val roomRepository: RoomRepository,
    private val roomChanges: Flow<RoomStateChange>,
    private val localIdentity: LocalIdentity,
    private val config: StateFlow<OrchestratorConfig>,
    private val clock: Clock,
    private val spaceViews: SpaceViewReader,
    private val roomEvents: RoomEventProjector,
) : CallService {

    /** One device of another account in a room's call, or one of our own account's other devices. */
    private data class Remote(
        val account: AccountId,
        val device: PeerId,
        val joinedAt: Instant,
        val flags: CallFlags,
        val watching: List<CallWatch>,
        val receiving: VideoLimit,
        val expiresAt: Instant,
    ) {
        /** How many videos this device sends whoever is [watching]. */
        fun videosTo(watching: List<CallWatch>): Int =
            watching.firstOrNull { it.account == account }?.sources.orEmpty().count { source ->
                when (source) {
                    WatchedSource.CAMERA -> flags.camera
                    WatchedSource.SCREEN -> flags.streaming
                }
            }
    }

    /** Why this device must leave its call; [superviseLeaves] re-checks it when the request runs. */
    private sealed interface LeaveIntent {
        /** Another device of our account joined later (§7.2); [joinedAt] is its join time. */
        data class Takeover(val joinedAt: Instant) : LeaveIntent

        /** We were removed from the room whose call we are in. */
        data class MemberRemoval(val roomId: RoomId) : LeaveIntent
    }

    // Serializes joining, leaving and changing our own flags; never held while [mutex] is wanted by a sender.
    private val ownMutex = Mutex()

    // Guarded by [mutex]: remote participants per room by handle, each room's type, rooms declined or left.
    private val mutex = Mutex()
    private val remotes = mutableMapOf<RoomId, MutableMap<CallHandle, Remote>>()
    private val roomTypes = mutableMapOf<RoomId, RoomType>()

    /** Rooms whose call doesn't ring here: declined or left, here or on another device of the account. */
    private val declined = mutableMapOf<RoomId, Decline>()

    /**
     * [here] is a decline of this device's own, which alone it tells the others. [keptUntil] keeps one for a call this
     * device hasn't heard of yet until the call can't ring any more; it is past for a call known.
     */
    private class Decline(val here: Boolean, val keptUntil: Instant = Instant.DISTANT_PAST)

    /** Our call that rings for others until [until], and whether a device of theirs [received] it. */
    private data class OutgoingRing(val until: Instant, val received: Boolean = false)

    // How calling the others goes in the call we started; null once somebody answered. Guarded by [mutex].
    private var outgoing: OutgoingRing? = null

    // The room whose call is being joined, which rings no more; written under [ownMutex], read by [recompute].
    @Volatile
    private var joining: RoomId? = null

    // The send time of the newest presence applied from each device (the sender's clock): an older one is stale.
    private val lastSentAt = mutableMapOf<CallHandle, Instant>()
    private var selfMuted = false
    private var selfDeafened = false
    private var transmitting = true

    // Local mute per account (device null) and per device; a device's entry wins over its account's.
    private val userMuted = mutableMapOf<Pair<AccountId, PeerId?>, Boolean>()

    // Playback volume per account (device null) and per device, and per account's screen share sound.
    private val userVolume = mutableMapOf<Pair<AccountId, PeerId?>, Double>()
    private val streamVolume = mutableMapOf<AccountId, Double>()

    // The most video this device receives, its bitrate for all of it together.
    private var receiveLimit = VideoLimit.NONE

    // Our presence no longer asks for what it should: a video more or less to split the bitrate between.
    private val ownStale = Channel<Unit>(Channel.CONFLATED)

    // Whether each received audio stream was last switched on, so only changes reach [media].
    private val streamsEnabled = mutableMapOf<RemoteStreamId, Boolean>()

    // The volume each received audio stream was last set to, so only changes reach [media].
    private val streamVolumes = mutableMapOf<RemoteStreamId, Double>()

    // Voice rooms read SPEAK as WRITE (I15). [silenced] are the accounts of the call's room without it: their audio
    // is never played here, and without it ourselves ([canSpeak]) the microphone stays muted. Guarded by [mutex].
    private var silenced = emptySet<AccountId>()
    private var canSpeak = true

    // The microphone's processing for the next join, and when it sends besides mute; guarded by [ownMutex].
    private var inputOptions = AudioOptions()
    private var inputGate: VoiceGate = VoiceGate.VoiceActivity()

    // Whether speech is heard now, and the listener that hears it for the open microphone; guarded by [ownMutex].
    private var speaking = false
    private var speechJob: Job? = null

    // Whether our microphone is switched on to send; read by [publishLevels].
    @Volatile
    private var micOn = false

    // The scope [start] runs in, where the speech listener is launched.
    private var serviceScope: CoroutineScope? = null

    // The current call's microphone; written under [ownMutex], read by [recompute].
    @Volatile
    private var mic: LocalSourceId? = null

    // When the open microphone took over from one that ended by itself; null for one opened otherwise. Under [ownMutex].
    private var micReplacedAt: Instant? = null

    // The sources handed to the current call by kind, closed with it; written under [ownMutex].
    @Volatile
    private var published: Map<SourceKind, LocalSourceId> = emptyMap()

    private val callsFlow = MutableStateFlow<Map<RoomId, RoomCall>>(emptyMap())
    override val calls: StateFlow<Map<RoomId, RoomCall>> = callsFlow.asStateFlow()

    private val currentFlow = MutableStateFlow<CurrentCall?>(null)
    override val current: StateFlow<CurrentCall?> = currentFlow.asStateFlow()

    private val audioLevelsFlow = MutableStateFlow(AudioLevels.NONE)
    override val audioLevels: StateFlow<AudioLevels> = audioLevelsFlow.asStateFlow()

    private val ringingFlow = MutableStateFlow<Set<RoomId>>(emptySet())
    override val ringing: StateFlow<Set<RoomId>> = ringingFlow.asStateFlow()

    private var jobs: List<Job> = emptyList()

    // Leave requests from the shared collectors, executed by [superviseLeaves] so no leave runs on the
    // presence path itself. Rare events: one entry per takeover or membership removal.
    private val leaveIntents = Channel<LeaveIntent>(Channel.UNLIMITED)

    fun start(scope: CoroutineScope) {
        serviceScope = scope
        jobs = listOf(
            scope.launch {
                callCarrier.inbound.collect {
                    guarded(LogComponent.CALLS, LogEvent.CALL_HANDLING_FAILED, "Failed to handle call presence") {
                        onInbound(it)
                    }
                }
            },
            scope.launch {
                roomChanges.collect {
                    guarded(LogComponent.CALLS, LogEvent.CALL_HANDLING_FAILED, "Failed to handle room change") {
                        onRoomChange(it)
                    }
                }
            },
            scope.launch {
                callCarrier.inboundStreams.collect {
                    guarded(LogComponent.CALLS, LogEvent.CALL_HANDLING_FAILED, "Failed to handle call streams") {
                        recompute()
                    }
                }
            },
            scope.launch {
                callCarrier.connections.collect {
                    guarded(LogComponent.CALLS, LogEvent.CALL_HANDLING_FAILED, "Failed to handle call connections") {
                        recompute()
                    }
                }
            },
            scope.launch {
                callCarrier.audioLevels.collect {
                    guarded(LogComponent.CALLS, LogEvent.CALL_HANDLING_FAILED, "Failed to handle call levels") {
                        publishLevels(it)
                    }
                }
            },
            scope.launch {
                var known = emptySet<RoomId>()
                ownDevices.declinedElsewhere.collect { rooms ->
                    guarded(LogComponent.CALLS, LogEvent.CALL_HANDLING_FAILED, "Failed to handle a declined call") {
                        onDeclinedElsewhere(declinedNow = rooms - known, withdrawn = known - rooms)
                    }
                    known = rooms
                }
            },
            scope.launch {
                media.endedSources.collect { source ->
                    guarded(LogComponent.CALLS, LogEvent.CALL_HANDLING_FAILED, "Failed to handle an ended source") {
                        onSourceEnded(source)
                    }
                }
            },
            scope.launch {
                media.limitedOpened.collect {
                    guarded(LogComponent.CALLS, LogEvent.CALL_HANDLING_FAILED, "Failed to route a limited video") {
                        recompute()
                    }
                }
            },
            scope.launch {
                for (stale in ownStale) {
                    guarded(LogComponent.CALLS, LogEvent.CALL_HANDLING_FAILED, "Failed to update call presence") {
                        updateOwn()
                    }
                }
            },
            scope.launch { superviseLeaves() },
            scope.launch {
                while (true) {
                    delay(config.value.callExpiryTick)
                    guarded(LogComponent.CALLS, LogEvent.CALL_HANDLING_FAILED, "Failed to handle call tick") {
                        mutex.withLock { expireLocked(clock.now()) }
                        recompute()
                    }
                }
            },
            scope.launch {
                while (true) {
                    delay(config.value.callPresenceInterval)
                    guarded(LogComponent.CALLS, LogEvent.CALL_HANDLING_FAILED, "Failed to refresh call presence") {
                        localCallState.own.value?.let { announce(it, CallPresenceState.JOINED) }
                    }
                }
            },
        )
    }

    /** The system ended [source]: a published one is unpublished, the microphone gives way to another. */
    private suspend fun onSourceEnded(source: LocalSourceId) {
        ownMutex.withLock {
            if (source == mic) replaceMicLocked()
            published.entries.firstOrNull { it.value == source }?.let { stopPublishingLocked(it.key) }
        }
        recompute()
    }

    /** Opens a microphone in place of the ended one; none when there is none, or a replacement ended at once. */
    private suspend fun replaceMicLocked() {
        val own = localCallState.own.value ?: return
        val now = clock.now()
        val failing = micReplacedAt?.let { now - it < config.value.callMicrophoneRetryAfter } ?: false
        mic = if (failing) null else media.openMic(inputOptions)
        micReplacedAt = now
        if (mic == null) {
            AppLog.warn(LogComponent.CALLS, LogEvent.CALL_HANDLING_FAILED, "The microphone ended; listening only")
        }
        restartSpeechLocked()
        applyFlags(own.flags)
    }

    /**
     * Executes the collected leave requests, one at a time, off the shared presence path: a leave fans out
     * over the network and appends to the call log, so the collector must not run one inline. Each request
     * re-checks its condition under [ownMutex] because the call may have moved on while it queued.
     */
    private suspend fun superviseLeaves() {
        for (intent in leaveIntents) {
            val left = guarded(LogComponent.CALLS, LogEvent.CALL_HANDLING_FAILED, "Failed to leave the call") {
                ownMutex.withLock {
                    val own = localCallState.own.value ?: return@withLock false
                    val leaving = when (intent) {
                        is LeaveIntent.Takeover -> intent.joinedAt > own.joinedAt
                        is LeaveIntent.MemberRemoval -> own.roomId == intent.roomId
                    }
                    if (leaving) leaveLocked(logged = intent is LeaveIntent.Takeover)
                    leaving
                }
            }
            if (left == true) recompute()
        }
    }

    /**
     * Leaves the current call (best effort: peers expire us anyway) and forgets every call. The account's other devices
     * are not told that the declines are gone: the calls may still ring there.
     */
    suspend fun stop() {
        guarded(LogComponent.CALLS, LogEvent.CALL_HANDLING_FAILED, "Failed to leave on stop") { leave() }
        jobs.forEach { it.cancel() }
        jobs = emptyList()
        mutex.withLock {
            remotes.clear()
            roomTypes.clear()
            silenced = emptySet()
            canSpeak = true
            declined.clear()
            lastSentAt.clear()
            streamsEnabled.clear()
            streamVolumes.clear()
        }
        callsFlow.value = emptyMap()
        currentFlow.value = null
        audioLevelsFlow.value = AudioLevels.NONE
        ringingFlow.value = emptySet()
    }

    override suspend fun join(roomId: RoomId): Outcome<JoinRefusal> {
        // A call is the first write to a DM as much as a message is (docs/modules/friends/friends.md §3.3).
        try {
            roomEvents.ensureDerivedRoom(roomId)
        } catch (_: DagException) {
            return Outcome.Refused(JoinRefusal.NOT_READY)
        }
        val room = roomRepository.roomOf(roomId)
        if (room == null || !holdsCalls(room)) return Outcome.Refused(JoinRefusal.ROOM_GONE)
        val local = localIdentity.getLocalAccountId()
        val row = roomRepository.memberRowOf(roomId, local)
        if (row?.status != RoomMemberStatus.ACTIVE) return Outcome.Refused(JoinRefusal.NOT_MEMBER)
        ownMutex.withLock {
            val existing = localCallState.own.value
            if (existing?.roomId == roomId) return Outcome.Published
            // Told before the slow part: a ringtone that goes on would sound into the opening microphone.
            joining = roomId
            try {
                recompute()
                if (existing != null) leaveLocked()
                enterLocked(room)
            } finally {
                joining = null
            }
        }
        recompute()
        return Outcome.Published
    }

    /** Joins [room]'s call: our place in it, the microphone, and telling the others. Under [ownMutex]. */
    private suspend fun enterLocked(room: Room) {
        val roomId = room.roomId
        refreshSpeakers(roomId)
        val (own, first) = mutex.withLock {
            roomTypes[roomId] = room.type
            val first = remotes[roomId].isNullOrEmpty()
            // Starting a call that rings wakes the other members' offline devices; joining one in progress doesn't,
            // since whoever started it woke them already.
            outgoing = if (first && room.type in RINGING_ROOM_TYPES) {
                OutgoingRing(until = clock.now() + config.value.callRingWindow)
            } else {
                null
            }
            OwnCall(
                roomId = roomId,
                joinedAt = clock.now(),
                flags = selfFlagsLocked(),
                watching = emptyList(),
                receiving = receivingLocked(roomId, watching = emptyList()),
            ) to first
        }
        localCallState.set(own)
        AppLog.info(LogComponent.CALLS, LogEvent.CALL_JOINED, "Joined call", mapOf("roomId" to roomId))
        mic = media.openMic(inputOptions)
        restartSpeechLocked()
        applyFlags(own.flags)
        announce(own, CallPresenceState.JOINED, ring = first && room.type in RINGING_ROOM_TYPES)
        guarded(LogComponent.CALLS, LogEvent.CALL_HANDLING_FAILED, "Failed to write the call join") {
            log.write(roomId, CallChange.JOINED, boundary = first)
        }
    }

    override suspend fun leave() {
        ownMutex.withLock { leaveLocked() }
        recompute()
    }

    /** Leaves the current call; [logged] is false once we are no longer a member and may not write in the room. */
    private suspend fun leaveLocked(logged: Boolean = true) {
        val own = localCallState.own.value ?: return
        localCallState.set(null)
        callCarrier.setOutgoingMedia(emptyMap())
        mic?.let { media.closeSource(it) }
        mic = null
        micReplacedAt = null
        restartSpeechLocked()
        micOn = false
        published.values.forEach { media.closeSource(it) }
        published = emptyMap()
        AppLog.info(LogComponent.CALLS, LogEvent.CALL_LEFT, "Left call", mapOf("roomId" to own.roomId))
        // A call we just left does not ring us back while it is young; the room's next call rings again.
        mutex.withLock {
            declined[own.roomId] = Decline(here = true)
            outgoing = null
        }
        announce(own, CallPresenceState.LEFT)
        if (logged) {
            val last = mutex.withLock { remotes[own.roomId].isNullOrEmpty() }
            guarded(LogComponent.CALLS, LogEvent.CALL_HANDLING_FAILED, "Failed to write the call leave") {
                log.write(own.roomId, CallChange.LEFT, boundary = last)
            }
        }
    }

    override suspend fun decline(roomId: RoomId) {
        mutex.withLock { if (roomId in ringingFlow.value) declined[roomId] = Decline(here = true) }
        recompute()
    }

    /**
     * The user declined the calls of [declinedNow] on another device: they don't ring here either. Those of [withdrawn]
     * are over there, so one this device never heard of doesn't silence the room's next call.
     */
    private suspend fun onDeclinedElsewhere(declinedNow: Set<RoomId>, withdrawn: Set<RoomId>) {
        mutex.withLock {
            withdrawn.forEach { if (declined[it]?.here == false && it !in callsFlow.value) declined -= it }
            val until = clock.now() + config.value.callRingWindow
            declinedNow.forEach { if (declined[it]?.here != true) declined[it] = Decline(here = false, keptUntil = until) }
        }
        recompute()
    }

    override suspend fun setMuted(muted: Boolean) {
        mutex.withLock { selfMuted = muted }
        updateOwn()
    }

    override suspend fun setDeafened(deafened: Boolean) {
        mutex.withLock { selfDeafened = deafened }
        updateOwn()
    }

    override suspend fun setTransmitting(on: Boolean) {
        mutex.withLock { transmitting = on }
        ownMutex.withLock { localCallState.own.value?.let { applyFlags(it.flags) } }
        recompute()
    }

    override suspend fun setUserMuted(account: AccountId, muted: Boolean, device: PeerId?) {
        mutex.withLock { userMuted[account to device] = muted }
        recompute()
    }

    override suspend fun setUserVolume(account: AccountId, volume: Double, device: PeerId?) {
        require(volume in 0.0..2.0) { "Volume is 0 to 2, not $volume" }
        mutex.withLock { userVolume[account to device] = volume }
        recompute()
    }

    override suspend fun setStreamVolume(account: AccountId, volume: Double) {
        require(volume in 0.0..2.0) { "Volume is 0 to 2, not $volume" }
        mutex.withLock { streamVolume[account] = volume }
        recompute()
    }

    override suspend fun setReceiveLimit(limit: VideoLimit) {
        mutex.withLock { receiveLimit = limit }
        updateOwn()
    }

    override suspend fun setInput(device: MediaDeviceId?, audio: AudioOptions, gate: VoiceGate) {
        media.setCaptureDevice(device)
        ownMutex.withLock {
            val own = localCallState.own.value
            // Without a microphone, the choice may be of one that works.
            val reopen = audio != inputOptions || mic == null
            val regate = gate != inputGate
            inputOptions = audio
            inputGate = gate
            if (own == null || !(reopen || regate)) return@withLock
            if (reopen) {
                // Processing is fixed when a microphone opens: the open one reopens, and [publish] routes it anew.
                mic?.let { media.closeSource(it) }
                mic = media.openMic(audio)
                micReplacedAt = null
            }
            restartSpeechLocked()
            applyFlags(own.flags)
        }
        recompute()
    }

    override suspend fun publish(kind: SourceKind, source: LocalSourceId): Outcome<PublishRefusal> {
        require(kind != SourceKind.MIC) { "The microphone opens with join; it is not published" }
        val result = ownMutex.withLock {
            val own = localCallState.own.value ?: return@withLock Outcome.Refused(PublishRefusal.NOT_IN_CALL)
            if (!media.isOpen(source)) return@withLock Outcome.Refused(PublishRefusal.SOURCE_CLOSED)
            if (kind == SourceKind.SCREEN_AUDIO && SourceKind.SCREEN !in published) {
                return@withLock Outcome.Refused(PublishRefusal.NO_SCREEN)
            }
            require(source != mic && published.none { (other, it) -> it == source && other != kind }) {
                "A source is published once: not the call's microphone, not under two kinds"
            }
            val previous = published[kind]
            published = published + (kind to source)
            if (previous != null && previous != source) media.closeSource(previous)
            // A new screen's sound is its own: the old one's goes.
            if (kind == SourceKind.SCREEN && previous != source) unpublishLocked(SourceKind.SCREEN_AUDIO)
            AppLog.info(
                LogComponent.CALLS,
                LogEvent.CALL_SOURCE_PUBLISHED,
                "Published to the call",
                mapOf("kind" to kind)
            )
            updateOwnLocked(own)
            Outcome.Published
        }
        recompute()
        return result
    }

    override suspend fun unpublish(kind: SourceKind) {
        require(kind != SourceKind.MIC) { "The microphone opens with join; it is not published" }
        ownMutex.withLock { stopPublishingLocked(kind) }
        recompute()
    }

    /** Stops [kind], a screen's sound with it, and tells the others. Under [ownMutex]. */
    private suspend fun stopPublishingLocked(kind: SourceKind) {
        if (!unpublishLocked(kind)) return
        if (kind == SourceKind.SCREEN) unpublishLocked(SourceKind.SCREEN_AUDIO)
        localCallState.own.value?.let { updateOwnLocked(it) }
    }

    /** Takes [kind] out of [published] and closes it; false when nothing was. Under [ownMutex]. */
    private fun unpublishLocked(kind: SourceKind): Boolean {
        val source = published[kind] ?: return false
        published = published - kind
        media.closeSource(source)
        return true
    }

    override suspend fun watch(account: AccountId, kind: SourceKind) = setWatching(account, kind, on = true)

    override suspend fun stopWatching(account: AccountId, kind: SourceKind) = setWatching(account, kind, on = false)

    private suspend fun setWatching(account: AccountId, kind: SourceKind, on: Boolean) {
        require(kind == SourceKind.CAMERA || kind == SourceKind.SCREEN) { "Only a camera or a screen is watched" }
        val source = kind.watched
        ownMutex.withLock {
            val own = localCallState.own.value ?: return@withLock
            val sources = own.watching.firstOrNull { it.account == account }?.sources.orEmpty()
            val updated = if (on) sources + source else sources - source
            if (updated == sources) return@withLock
            val others = own.watching.filter { it.account != account }
            updateOwnLocked(own.copy(watching = if (updated.isEmpty()) others else others + CallWatch(account, updated)))
        }
        recompute()
    }

    /** Brings our flags and what we ask for up to date, and tells the others of a change. */
    private suspend fun updateOwn() {
        ownMutex.withLock { localCallState.own.value?.let { updateOwnLocked(it) } }
        recompute()
    }

    /**
     * Takes [own], with our current flags and what we ask for now, as our place in the call, and announces it if it
     * changed. Under [ownMutex].
     */
    private suspend fun updateOwnLocked(own: OwnCall) {
        val current = localCallState.own.value ?: return
        val updated = mutex.withLock {
            own.copy(flags = selfFlagsLocked(), receiving = receivingLocked(own.roomId, own.watching))
        }
        if (updated != current) {
            localCallState.set(updated)
            applyFlags(updated.flags)
            announce(updated, CallPresenceState.JOINED)
        }
    }

    /**
     * Mute, and the voice gate or push-to-talk, turn our microphone off. Under [ownMutex], while in a call; the
     * self-speaking ring follows the result.
     */
    private suspend fun applyFlags(flags: CallFlags) {
        val source = mic
        val on = source != null && !flags.muted && when (inputGate) {
            is VoiceGate.VoiceActivity -> speaking
            VoiceGate.PushToTalk -> mutex.withLock { transmitting }
        }
        source?.let { media.setSourceEnabled(it, enabled = on) }
        micOn = on
        audioLevelsFlow.update { it.copy(selfSpeaking = on) }
    }

    /**
     * Stops the speech listener and, when the microphone is open under a voice gate, starts a new one for it. A new
     * listener does not learn the speech before it, so speaking starts false. Under [ownMutex]; the caller applies
     * the flags.
     */
    private fun restartSpeechLocked() {
        speechJob?.cancel()
        speechJob = null
        speaking = false
        val gate = inputGate
        if (mic == null || gate !is VoiceGate.VoiceActivity) return
        speechJob = checkNotNull(serviceScope).launch {
            // Our level is read (fast) only while a loudness check collects it.
            media.speech(gate, callCarrier.inputLevel()).collect { heard ->
                ownMutex.withLock {
                    // A listener cancelled while it waited for the lock must not change the gate after its successor.
                    currentCoroutineContext().ensureActive()
                    speaking = heard
                    localCallState.own.value?.let { applyFlags(it.flags) }
                }
            }
        }
    }

    /** What the others are asked for while we watch [watching]: [receiveLimit], its bitrate split between their videos. */
    private fun receivingLocked(roomId: RoomId, watching: List<CallWatch>): CallVideoLimit {
        val videos = remotes[roomId].orEmpty().values.sumOf { it.videosTo(watching) }.coerceAtLeast(1)
        return CallVideoLimit(
            maxWidth = receiveLimit.maxSize?.width,
            maxHeight = receiveLimit.maxSize?.height,
            maxFrameRate = receiveLimit.maxFrameRate,
            maxBitrateBps = receiveLimit.maxBitrate?.let {
                (it.bitsPerSecond / videos).coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
            },
        )
    }

    private fun videoLimit(wire: CallVideoLimit): VideoLimit {
        val width = wire.maxWidth
        val height = wire.maxHeight
        return VideoLimit(
            maxSize = if (width == null || height == null) null else VideoSize(width, height),
            maxFrameRate = wire.maxFrameRate?.coerceAtMost(VideoFormat.MAX_FRAME_RATE),
            maxBitrate = wire.maxBitrateBps?.let { Bitrate(it.toLong()) },
        )
    }

    private fun selfFlagsLocked(): CallFlags = CallFlags(
        muted = selfMuted || selfDeafened || !canSpeak,
        deafened = selfDeafened,
        camera = SourceKind.CAMERA in published,
        streaming = SourceKind.SCREEN in published,
    )

    /**
     * Sends [own] as [state] to the room's members, our own account's other devices included. With [ring] the call
     * rings for the others, so their offline devices are woken by push (docs/modules/mobile/push-notifications.md); ours
     * aren't, since a call we are in never rings for us.
     */
    private suspend fun announce(own: OwnCall, state: CallPresenceState, ring: Boolean = false) {
        val members = roomRepository.membersOfRoom(own.roomId)
        if (members.isEmpty()) return
        guarded(
            LogComponent.CALLS,
            LogEvent.CALL_PRESENCE_SEND_FAILED,
            "Call presence not sent",
            fields = mapOf("roomId" to own.roomId),
            level = LogLevel.WARN,
        ) {
            val presence = localCallState.presenceOf(own, state)
            if (ring) {
                val local = localIdentity.getLocalAccountId()
                val (ours, others) = members.partition { it == local }
                callCarrier.sendPresence(others, presence, ringingFor = config.value.callRingWindow)
                callCarrier.sendPresence(ours, presence)
            } else {
                callCarrier.sendPresence(members, presence)
            }
        }
    }

    private suspend fun onInbound(event: CallInbound) {
        when (event) {
            is CallInbound.LoggedOff -> mutex.withLock {
                remotes.values.forEach { it.remove(event.handle) }
                lastSentAt.remove(event.handle)
            }
            is CallInbound.RingReceived -> mutex.withLock {
                if (localCallState.own.value?.roomId == event.roomId) outgoing = outgoing?.copy(received = true)
            }
            is CallInbound.Presence -> onPresence(event)
        }
        recompute()
    }

    private suspend fun onPresence(event: CallInbound.Presence) {
        val presence = event.presence
        val roomId = presence.roomId
        // Presence takes Tor or WebRTC, whichever is open, so a newer one can overtake an older: newest wins. One
        // older by more than it lives was not overtaken: the sender's clock went back, and it counts.
        val sentAt = presence.sentAt
        val lifetime = presence.intervalMillis.milliseconds * config.value.callPresenceExpiryFactor
        val stale = mutex.withLock {
            val last = lastSentAt[event.handle]
            (last != null && sentAt < last && last - sentAt < lifetime)
                .also { if (!it) lastSentAt[event.handle] = sentAt }
        }
        if (stale) {
            AppLog.debug(
                LogComponent.CALLS,
                LogEvent.CALL_PRESENCE_DROPPED,
                "Stale call presence dropped",
                mapOf("roomId" to roomId, "account" to event.account),
            )
            return
        }
        if (presence.state == CallPresenceState.LEFT) {
            mutex.withLock { remotes[roomId]?.remove(event.handle) }
            return
        }
        // Authorization is ours (§4.3): only an active member of a room that holds calls is in its call.
        val room = roomRepository.roomOf(roomId)
        val member = roomRepository.memberRowOf(roomId, event.account)?.status == RoomMemberStatus.ACTIVE
        if (room == null || !holdsCalls(room) || !member) {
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
            receiving = videoLimit(presence.receiving),
            expiresAt = event.receivedAt + lifetime,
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
     * takes over, so this one leaves. Presence reaches our own devices, so no packet is needed; the leave is
     * queued, and [superviseLeaves] re-checks it under [ownMutex] — a call joined after this device's
     * presence came in stays.
     */
    private suspend fun enforceSingleDevice(account: AccountId, remote: Remote) {
        if (!config.value.singleDevicePerCall || account != localIdentity.getLocalAccountId()) return
        leaveIntents.trySend(LeaveIntent.Takeover(remote.joinedAt))
    }

    private suspend fun onRoomChange(change: RoomStateChange) {
        when (change) {
            is RoomStateChange.MemberRemoved -> onMemberRemoved(change)
            is RoomStateChange.AccessChanged,
            is RoomStateChange.MemberAdded -> onSpeakersChanged(change.roomId)

            is RoomStateChange.RoomCommitted,
            is RoomStateChange.MemberRoleChanged,
            is RoomStateChange.AuthorizationChanged,
            is RoomStateChange.SpaceChanged,
            is RoomStateChange.RelationChanged,
            is RoomStateChange.AccountSettingsChanged -> Unit
        }
    }

    /** Who may speak in the room of our call changed: our own muting and whom we hear follow. */
    private suspend fun onSpeakersChanged(roomId: RoomId) {
        if (localCallState.own.value?.roomId != roomId) return
        refreshSpeakers(roomId)
        updateOwn()
    }

    /** Reads who in [roomId] lacks `WRITE` (SPEAK). */
    private suspend fun refreshSpeakers(roomId: RoomId) {
        val local = localIdentity.getLocalAccountId()
        val voiceless = roomRepository.memberStatusesOfRoom(roomId)
            .filter { it.status == RoomMemberStatus.ACTIVE && AccessBit.WRITE !in it.accessBits }
            .map { it.accountId }
            .toSet()
        mutex.withLock {
            silenced = voiceless
            canSpeak = local !in voiceless
        }
    }

    private suspend fun onMemberRemoved(change: RoomStateChange.MemberRemoved) {
        mutex.withLock {
            remotes[change.roomId]?.entries?.removeAll { it.value.account == change.accountId }
        }
        if (change.accountId == localIdentity.getLocalAccountId()) {
            leaveIntents.trySend(LeaveIntent.MemberRemoval(change.roomId))
        }
        recompute()
    }

    private fun expireLocked(now: Instant) {
        remotes.values.forEach { byHandle -> byHandle.entries.removeAll { it.value.expiresAt <= now } }
        remotes.entries.removeAll { it.value.isEmpty() }
    }

    /** Recomputes [calls], [current] and [ringing] from the state. */
    private suspend fun recompute() {
        val local = localIdentity.getLocalAccountId()
        // Before our place in the call: leaving gives that up first, so it never looks like a lost microphone.
        val microphone = mic != null
        val own = localCallState.own.value
        val now = clock.now()
        mutex.withLock {
            expireLocked(now)
            val rooms = remotes.keys + listOfNotNull(own?.roomId)
            val calls = rooms.associateWith { roomId -> roomCallLocked(roomId, local, own) }
            for ((room, decline) in declined.toMap()) {
                if (room in calls) declined[room] = Decline(decline.here) else if (decline.keptUntil <= now) declined -= room
            }
            val ringWindow = config.value.callRingWindow
            val young = calls.values.filter { call -> call.participants.all { now - it.joinedAt < ringWindow } }
            // Told while the call may ring elsewhere, so that the room's next call rings again.
            ownDevices.setDeclined(young.map { it.roomId }.filter { declined[it]?.here == true }.toSet())
            val ringing = young.filter { call ->
                roomTypes[call.roomId] in RINGING_ROOM_TYPES &&
                        call.roomId !in declined &&
                        call.roomId != joining &&
                        call.participants.none { it.account == local }
            }.map { it.roomId }.toSet()
            if (own != null && remotes[own.roomId].orEmpty().values.any { it.account != local }) outgoing = null
            callsFlow.value = calls
            ringingFlow.value = ringing
            currentFlow.value = own?.let {
                CurrentCall(
                    it.roomId,
                    SelfCallState(
                        muted = it.flags.muted,
                        deafened = it.flags.deafened,
                        transmitting = transmitting,
                        published = published,
                        watching = it.watching.associate { watch -> watch.account to watch.sources.map { s -> s.kind }.toSet() },
                        microphone = microphone,
                    ),
                    peersLocked(it.roomId),
                    outgoing?.let { ring ->
                        when {
                            now >= ring.until -> RingOut.UNANSWERED
                            ring.received -> RingOut.RINGING
                            else -> RingOut.CONNECTING
                        }
                    },
                )
            }
            if (own == null) audioLevelsFlow.value = AudioLevels.NONE
            if (own != null && own.receiving != receivingLocked(own.roomId, own.watching)) ownStale.trySend(Unit)
            callCarrier.setOutgoingMedia(own?.let { routesLocked(it, local) }.orEmpty())
            switchStreamsLocked(own)
        }
    }

    /**
     * Where our sources go (§7.3): the microphone to every other device in our call, a published camera or screen
     * only to the devices whose presence watches it from our account. Viewers who take less than the whole video get it as
     * a source of its own (§9), which carries their limit past the router.
     */
    private fun routesLocked(own: OwnCall, local: AccountId): Map<LocalSourceId, Set<CallHandle>> {
        val inCall = remotes[own.roomId].orEmpty()
        val routes = mutableMapOf<LocalSourceId, Set<CallHandle>>()
        mic?.let { if (inCall.isNotEmpty()) routes[it] = inCall.keys.toSet() }
        for ((kind, source) in published) {
            val targets = inCall.filterValues { isWatching(it.watching, local, kind.watched) }
            if (kind == SourceKind.SCREEN_AUDIO) {
                if (targets.isNotEmpty()) routes[source] = targets.keys.toSet()
                continue
            }
            val limited = media.limited(source, targets.values.map { it.receiving }.toSet())
            for ((handle, remote) in targets) {
                // One still opening is routed once it is there ([CallMedia.limitedOpened]), not the whole video meanwhile.
                val sent = limited[remote.receiving] ?: continue
                routes[sent] = routes[sent].orEmpty() + handle
            }
        }
        return routes
    }

    /** The other devices in [roomId]'s call, with how their media connects and what they send us. */
    private fun peersLocked(roomId: RoomId): List<CallPeer> {
        val connections = callCarrier.connections.value
        val inbound = callCarrier.inboundStreams.value
        return remotes[roomId].orEmpty().entries.sortedBy { it.value.joinedAt }.map { (handle, remote) ->
            CallPeer(
                account = remote.account,
                device = remote.device,
                connection = connections[handle] ?: PeerConnectionState.CONNECTING,
                streams = inbound[handle].orEmpty().entries.associate { (stream, kind) -> kind to stream },
            )
        }
    }

    /** Hands [levels] up keyed by the peers' device ids, for the devices in our call only. */
    private suspend fun publishLevels(levels: CallAudioLevels) {
        val own = localCallState.own.value
        audioLevelsFlow.value = if (own == null) {
            AudioLevels.NONE
        } else {
            val inCall = mutex.withLock { remotes[own.roomId].orEmpty().toMap() }
            AudioLevels(
                self = levels.self.toFloat(),
                selfSpeaking = micOn,
                peers = levels.byHandle.mapNotNull { (handle, level) ->
                    inCall[handle]?.let { it.device to level.toFloat() }
                }.toMap(),
            )
        }
    }

    /**
     * Switches each received stream on when it comes from a device in our call: audio when it is heard here (not
     * deafened, not muted for this user), a camera or screen while we watch it, a screen's sound when both hold.
     */
    private fun switchStreamsLocked(own: OwnCall?) {
        val inCall = own?.let { remotes[it.roomId] }.orEmpty()
        val wanted = callCarrier.inboundStreams.value.flatMap { (handle, streams) ->
            val remote = inCall[handle]
            streams.map { (stream, role) ->
                stream to (own != null && remote != null && when (role) {
                    SourceKind.MIC -> !own.flags.deafened && !userMutedLocked(remote) && remote.account !in silenced
                    SourceKind.CAMERA -> isWatching(own.watching, remote.account, WatchedSource.CAMERA)
                    SourceKind.SCREEN -> isWatching(own.watching, remote.account, WatchedSource.SCREEN)
                    SourceKind.SCREEN_AUDIO -> !own.flags.deafened && !userMutedLocked(remote) &&
                            remote.account !in silenced && isWatching(
                        own.watching,
                        remote.account,
                        WatchedSource.SCREEN
                    )
                })
            }
        }.toMap()
        for ((stream, on) in wanted) {
            if (streamsEnabled[stream] != on) media.setStreamEnabled(stream, on)
        }
        streamsEnabled.clear()
        streamsEnabled.putAll(wanted)
        val volumes = callCarrier.inboundStreams.value.flatMap { (handle, streams) ->
            val remote = inCall[handle]
            streams.mapNotNull { (stream, role) ->
                val volume = when (role) {
                    SourceKind.MIC -> remote?.let { userVolumeLocked(it) }
                    SourceKind.SCREEN_AUDIO -> remote?.let { streamVolume[it.account] ?: 1.0 }
                    SourceKind.CAMERA, SourceKind.SCREEN -> null
                }
                volume?.let { stream to it }
            }
        }.toMap()
        for ((stream, volume) in volumes) {
            if ((streamVolumes[stream] ?: 1.0) != volume) media.setStreamVolume(stream, volume)
        }
        streamVolumes.clear()
        streamVolumes.putAll(volumes)
    }

    private fun isWatching(watching: List<CallWatch>, account: AccountId, source: WatchedSource): Boolean =
        watching.any { it.account == account && source in it.sources }

    private fun userMutedLocked(remote: Remote): Boolean =
        userMuted[remote.account to remote.device] ?: userMuted[remote.account to null] ?: false

    private fun userVolumeLocked(remote: Remote): Double =
        userVolume[remote.account to remote.device] ?: userVolume[remote.account to null] ?: 1.0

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

    /**
     * A linked space's text channels hold no calls; its voice channels do, and so do standalone rooms of either
     * type (a room that only claims a space without the link is standalone).
     */
    private suspend fun holdsCalls(room: Room): Boolean = spaceViews.policyOf(room).holdsCalls

    private fun watchersOf(account: AccountId, devices: List<Device>): Map<SourceKind, Set<AccountId>> =
        WatchedSource.entries.associate { source ->
            source.kind to devices.filter { isWatching(it.watching, account, source) }.map { it.account }.toSet()
        }.filterValues { it.isNotEmpty() }
}
