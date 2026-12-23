package org.yapyap.orchestrator.read

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.yapyap.crypto.identity.LocalIdentity
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.logging.guarded
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.dag.DagEngine
import org.yapyap.orchestrator.fold.global.GlobalEventProjector
import org.yapyap.orchestrator.fold.global.IdentityStateChange
import org.yapyap.orchestrator.fold.room.RoomEventProjector
import org.yapyap.orchestrator.pipeline.InboundMessagePipeline
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.orchestrator.runtime.message.ReadPosition
import org.yapyap.orchestrator.runtime.message.RoomUnread
import org.yapyap.orchestrator.runtime.message.UnreadMessages
import org.yapyap.orchestrator.store.MessageRepository
import org.yapyap.orchestrator.store.PendingSyncRepository
import org.yapyap.orchestrator.store.RoomRepository
import org.yapyap.orchestrator.sync.SyncCoordinator
import org.yapyap.protocol.MAX_WIRE_ID_LIST
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.ReadStatePayload
import org.yapyap.routing.router.MessageCarrier
import kotlin.time.Instant

/**
 * What the user has not read yet, kept from the read positions and the rooms' history, and the exchange of read
 * positions with the account's other devices (docs/mobile/push-notifications.md §4).
 *
 * A message is unread when another account sent it and the room's read position doesn't cover it. Two things count as
 * read without a stored position: what came before the account joined the room, and, until another device of the
 * account has said what it read there, what was written before this device existed.
 *
 * Positions go out soon after a change to the devices that are linked, whole to a device that links, and by [sendOwed]
 * to every device, through relays where it is not reachable.
 */
internal class ReadTracker(
    private val positions: ReadPositions,
    private val walk: UnreadWalk,
    private val messages: MessageRepository,
    private val rooms: RoomRepository,
    private val pendingSyncs: PendingSyncRepository,
    private val pipeline: InboundMessagePipeline,
    private val dagEngine: DagEngine,
    private val roomEvents: RoomEventProjector,
    private val globalEvents: GlobalEventProjector,
    private val syncCoordinator: SyncCoordinator,
    private val messageCarrier: MessageCarrier,
    private val localIdentity: LocalIdentity,
    private val config: StateFlow<OrchestratorConfig>,
) {
    private val _unread = MutableStateFlow<Map<RoomId, RoomUnread>?>(null)

    /** The rooms with unread messages; null until they were counted for the first time. */
    val unread: StateFlow<Map<RoomId, RoomUnread>?> = _unread.asStateFlow()

    private val _missingNewest = MutableStateFlow<Set<RoomId>>(emptySet())

    /** The rooms whose newest messages this device knows of and is still fetching. */
    val missingNewest: StateFlow<Set<RoomId>> = _missingNewest.asStateFlow()

    /** Rooms to count again; a room that changes many times meanwhile is counted once. */
    private val stale = MutableStateFlow<Set<RoomId>>(emptySet())
    private val recount = Channel<Unit>(Channel.CONFLATED)

    /** Rooms read here since they were last sent: to the linked devices, and to every device. */
    private val unsentToLinked = MutableStateFlow<Set<RoomId>>(emptySet())
    private val owed = MutableStateFlow<Set<RoomId>>(emptySet())
    private val readHere = Channel<Unit>(Channel.CONFLATED)
    private val deviceLinked = Channel<Unit>(Channel.CONFLATED)

    private var jobs: List<Job> = emptyList()

    fun start(scope: CoroutineScope) {
        check(jobs.isEmpty()) { "ReadTracker already started" }
        jobs = listOf(
            scope.collecting(pipeline.ingestResults) { markStale(it.payload.roomId) },
            scope.collecting(dagEngine.verificationStateChanges) { markStale(it.roomId) },
            scope.collecting(roomEvents.stateChanges) { markStale(it.roomId) },
            scope.collecting(globalEvents.stateChanges) { change ->
                // The local device's own node may arrive after the rooms': it moves what counts as read in all of them.
                if (change is IdentityStateChange.DeviceAdded && change.deviceId == localIdentity.getLocalDeviceId()) {
                    rooms.allChatRoomIds().forEach(::markStale)
                }
            },
            scope.collecting(positions.received) { room ->
                markStale(room)
                requestUnknownTips(room, positions.position(room).position)
            },
            scope.collecting(messageCarrier.ownDeviceLinks) { deviceLinked.trySend(Unit) },
            scope.collecting(pendingSyncs.changes) { recount.trySend(Unit) },
            scope.launch { countRooms() },
            scope.launch { sendToLinked() },
            scope.launch { sendWholeOnLink() },
            scope.launch {
                // Tips received in an earlier run whose request was lost with it.
                guard("Requesting the messages of known read positions") {
                    positions.positions().forEach { (roomId, position) -> requestUnknownTips(roomId, position.position) }
                }
            },
        )
    }

    /** Sends what the other devices have not been told, then stops. */
    suspend fun stop() {
        if (jobs.isEmpty()) return
        guard("Sending read state before the stop") {
            if (sendOwed()) withTimeoutOrNull(config.value.stopSendWait) { messageCarrier.settle() }
        }
        jobs.forEach { it.cancelAndJoin() }
        jobs = emptyList()
    }

    /**
     * Marks everything [roomId] holds now as read. A message held without part of its history is marked alone, so an
     * earlier one that arrives later still counts as new.
     */
    suspend fun markRead(roomId: RoomId) {
        val changed = positions.advance(roomId) { current -> coveringAllHeld(roomId, current, readBefore(roomId)) }
        if (!changed) return
        owed.update { it + roomId }
        unsentToLinked.update { it + roomId }
        readHere.trySend(Unit)
        markStale(roomId)
    }

    /**
     * The unread messages of [roomId] that [beyond] doesn't cover either, and the position that covers them too.
     */
    suspend fun unreadMessages(roomId: RoomId, beyond: ReadPosition): UnreadMessages {
        val readBefore = readBefore(roomId)
        // The position first: a message arriving between the two is returned again later rather than never.
        val position = coveringAllHeld(roomId, beyond, readBefore)
        val read = positions.position(roomId).position
        val known = ReadPosition(read.tips + beyond.tips, read.single + beyond.single)
        return UnreadMessages(unreadItems(roomId, known, readBefore), position)
    }

    /** Sends the positions that changed here to every other device of the account; false when there were none. */
    suspend fun sendOwed(): Boolean {
        val changed = owed.getAndUpdate { emptySet() }
        if (changed.isEmpty()) return false
        return try {
            send(changed, linkedOnly = false)
        } catch (e: Exception) {
            owed.update { it + changed }
            throw e
        }
    }

    // --- Counting -----------------------------------------------------------------------

    private fun markStale(roomId: RoomId) {
        if (roomId == RoomId.GLOBAL) return
        stale.update { it + roomId }
        recount.trySend(Unit)
    }

    private suspend fun countRooms() {
        guard("Counting unread messages") {
            val all = rooms.allChatRoomIds()
            _unread.value = all.mapNotNull { room -> unreadOf(room)?.let { room to it } }.toMap()
        }
        recount.trySend(Unit)
        for (signal in recount) {
            guard("Reading which rooms miss messages") { _missingNewest.value = pendingSyncs.roomsMissingNewest() }
            for (room in stale.getAndUpdate { emptySet() }) {
                guard("Counting unread messages") {
                    val unread = unreadOf(room)
                    _unread.update { counted -> counted.orEmpty().let { if (unread == null) it - room else it + (room to unread) } }
                }
            }
        }
    }

    private suspend fun unreadOf(roomId: RoomId): RoomUnread? {
        val items = unreadItems(roomId, positions.position(roomId).position, readBefore(roomId))
        if (items.isEmpty()) return null
        return RoomUnread(
            count = items.size,
            first = items.firstOrNull { (it as? MessageDisplayItem.Text)?.threadRoot == null }?.messageId,
        )
    }

    /** The messages of [roomId] that count as unread at [read], oldest first: visible ones other accounts sent. */
    private suspend fun unreadItems(roomId: RoomId, read: ReadPosition, readBefore: Instant?): List<MessageDisplayItem> {
        val local = localIdentity.getLocalAccountId()
        val joinedAt = roomEvents.admissionOf(roomId, local)
        val known = if (joinedAt == null) read else read.copy(tips = read.tips + joinedAt)
        return walk.unread(roomId, known, readBefore).mapNotNull { stored ->
            val item = MessageDisplayItem.of(stored.payload)?.takeIf { it.accountId != local } ?: return@mapNotNull null
            item.takeIf { messages.isRenderable(roomId, it.messageId) }
        }
    }

    /**
     * When this device came to be, while it doesn't know what the account had read in [roomId] by then: no other
     * device has said, or what it named is still on its way. Null once it is known.
     */
    private suspend fun readBefore(roomId: RoomId): Instant? {
        val (position, baselineKnown) = positions.position(roomId)
        if (baselineKnown && position.tips.all { messages.findById(it) != null }) return null
        return globalEvents.deviceAddedAt(localIdentity.getLocalDeviceId())
    }

    /** [position] moved on to cover everything [roomId] holds now. */
    private suspend fun coveringAllHeld(roomId: RoomId, position: ReadPosition, readBefore: Instant?): ReadPosition {
        val frontier = messages.findRoomFrontier(roomId).map { it.payload.messageId }
        val tips = walk.withoutAncestors(roomId, position.tips + frontier)
        // What was read alone stays so until its history is complete and the tips reach it.
        val rest = unreadItems(roomId, ReadPosition(tips, emptySet()), readBefore)
        return ReadPosition(tips, rest.map { it.messageId }.toSet())
    }

    private suspend fun requestUnknownTips(roomId: RoomId, position: ReadPosition) {
        val unknown = position.tips.filter { messages.findById(it) == null }
        if (unknown.isEmpty()) return
        syncCoordinator.requestFrontierSync(
            roomId,
            unknown,
            senderAccount = null,
            candidates = setOf(localIdentity.getLocalAccountId()),
        )
    }

    // --- Sending ------------------------------------------------------------------------

    private suspend fun sendToLinked() {
        for (signal in readHere) {
            // Reading along marks a room once per message: they go out together.
            delay(config.value.readStateSendDelay)
            guard("Sending read state to linked devices") {
                send(unsentToLinked.getAndUpdate { emptySet() }, linkedOnly = true)
            }
        }
    }

    private suspend fun sendWholeOnLink() {
        for (signal in deviceLinked) {
            // A device's two links come up one after the other: both are served by one send.
            delay(config.value.readStateSendDelay)
            deviceLinked.tryReceive()
            guard("Sending read state to a device that linked") { send(positions.positions().keys, linkedOnly = true) }
        }
    }

    /** Whether there was anything to send. */
    private suspend fun send(roomIds: Set<RoomId>, linkedOnly: Boolean): Boolean {
        val rooms = roomIds.mapNotNull { room ->
            positions.position(room).position.tips.take(MAX_WIRE_ID_LIST).takeIf { it.isNotEmpty() }
                ?.let { ReadStatePayload.RoomTips(room, it) }
        }
        rooms.chunked(ReadStatePayload.MAX_ROOMS).forEach { messageCarrier.sendReadState(ReadStatePayload(it), linkedOnly) }
        return rooms.isNotEmpty()
    }

    private fun <T> CoroutineScope.collecting(flow: Flow<T>, handle: suspend (T) -> Unit): Job =
        launch { flow.collect { guard("Following what changes unread messages") { handle(it) } } }

    private suspend fun guard(what: String, block: suspend () -> Unit) {
        guarded(LogComponent.ORCHESTRATOR, LogEvent.READ_STATE_FAILED, "$what failed") { block() }
    }
}
