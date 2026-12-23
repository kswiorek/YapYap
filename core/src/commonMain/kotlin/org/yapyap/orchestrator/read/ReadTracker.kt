package org.yapyap.orchestrator.read

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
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
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.ReadStatePayload
import org.yapyap.routing.router.MessageCarrier
import kotlin.time.Instant

/**
 * What the user has not read yet, kept from the read positions and the rooms' history, and the exchange of read
 * positions with the account's other devices (docs/mobile/push-notifications.md §4).
 *
 * A message is unread when another account sent it and the room's read position doesn't cover it. Two things count as
 * read without a stored position: what came before the account joined the room, and, until a device of the account that
 * knows has said what was read there, what was written before this device existed.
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

    /** Rooms read here that the linked devices were not sent yet, and that not every device was. */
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
                positions.advance(room) { it.copy(tips = walk.withoutAncestors(room, it.tips)) }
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

    /** Sends what the other devices have not been told, waits for everything on its way to them, and stops. */
    suspend fun stop() {
        if (jobs.isEmpty()) return
        // Before the last send, so that nothing a cancelled one was sending is left out.
        jobs.forEach { it.cancelAndJoin() }
        jobs = emptyList()
        guard("Sending read state before the stop") {
            val wait = config.value.stopSendWait
            sendOwed()
            withTimeoutOrNull(wait) { messageCarrier.settle(ackWait = wait / 2) }
        }
    }

    /** Marks everything [roomId] holds now as read; a message still missing counts as new when it arrives. */
    suspend fun markRead(roomId: RoomId) {
        val changed = positions.advance(roomId) { current -> coveringAllHeld(roomId, current) }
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
        val position = coveringAllHeld(roomId, beyond)
        val beyondIds = unreadItems(roomId, beyond, readBefore).map { it.messageId }.toSet()
        val unread = unreadItems(roomId, positions.position(roomId).position, readBefore)
        return UnreadMessages(unread.filter { it.messageId in beyondIds }, position)
    }

    /** Those of [candidates] in [roomId] that are still unread. */
    suspend fun stillUnread(roomId: RoomId, candidates: Set<MessageId>): Set<MessageId> =
        unreadItems(roomId, positions.position(roomId).position, readBefore(roomId))
            .mapNotNullTo(mutableSetOf()) { item -> item.messageId.takeIf { it in candidates } }

    /** Sends the positions that changed here to every other device that may not have them; false when there were none. */
    suspend fun sendOwed(): Boolean {
        val changed = owed.getAndUpdate { emptySet() }
        var sent = false
        try {
            send(changed, linkedOnly = false)
            sent = true
        } finally {
            if (!sent) owed.update { it + changed }
        }
        return changed.isNotEmpty()
    }

    // --- Counting -----------------------------------------------------------------------

    private fun markStale(roomId: RoomId) {
        if (roomId == RoomId.GLOBAL) return
        stale.update { it + roomId }
        recount.trySend(Unit)
    }

    private suspend fun countRooms() {
        val counts = mutableMapOf<RoomId, RoomUnread>()
        var listed = false
        recount.trySend(Unit)
        for (signal in recount) {
            guard("Reading which rooms miss messages") { _missingNewest.value = pendingSyncs.roomsMissingNewest() }
            if (!listed) {
                guard("Listing the rooms to count") {
                    val all = rooms.allChatRoomIds()
                    stale.update { it + all }
                    listed = true
                }
            }
            val failed = stale.getAndUpdate { emptySet() }.filterNot { recountRoom(it, counts) }
            stale.update { it + failed }
            // The first counts are told only once they are all there: a room left out would look read.
            if (_unread.value != null || (listed && failed.isEmpty())) _unread.value = counts.toMap()
            delay(config.value.unreadRecountDelay)
        }
    }

    /** Counts [roomId] into [counts]; false when that failed, which leaves the last count. */
    private suspend fun recountRoom(roomId: RoomId, counts: MutableMap<RoomId, RoomUnread>): Boolean {
        var counted = false
        guard("Counting unread messages") {
            val unread = unreadOf(roomId)
            if (unread == null) counts -= roomId else counts[roomId] = unread
            counted = true
        }
        return counted
    }

    private suspend fun unreadOf(roomId: RoomId): RoomUnread? {
        val items = unreadItems(roomId, positions.position(roomId).position, readBefore(roomId))
        val last = items.lastOrNull() ?: return null
        return RoomUnread(
            count = items.size,
            first = items.firstOrNull { (it as? MessageDisplayItem.Text)?.threadRoot == null }?.messageId,
            last = last.messageId,
        )
    }

    /** The messages of [roomId] that count as unread at [read], oldest first: visible ones other accounts sent. */
    private suspend fun unreadItems(roomId: RoomId, read: ReadPosition, readBefore: Instant?): List<MessageDisplayItem> {
        val local = localIdentity.getLocalAccountId()
        val joinedAt = roomEvents.admissionOf(roomId, local)
        val known = if (joinedAt == null) read else read.copy(tips = read.tips + joinedAt)
        val items = walk.unread(roomId, known, readBefore)
            .mapNotNull { stored -> MessageDisplayItem.of(stored.payload)?.takeIf { it.accountId != local } }
        if (items.isEmpty()) return items
        val shown = messages.renderableAmong(roomId, items.map { it.messageId })
        return items.filter { it.messageId in shown }
    }

    /**
     * When this device came to be, while it doesn't know what the account had read in [roomId] by then: no device that
     * knows has said, or what it named is still on its way. Null once it is known. Until this device's own node has
     * arrived, nothing can be told apart from what is older.
     */
    private suspend fun readBefore(roomId: RoomId): Instant? {
        val (position, baselineKnown) = positions.position(roomId)
        if (baselineKnown && position.tips.all { messages.findById(it) != null }) return null
        return globalEvents.deviceAddedAt(localIdentity.getLocalDeviceId()) ?: Instant.DISTANT_FUTURE
    }

    /**
     * Whether this device knows all the account has read in [roomId]: it was told, or the account joined the room when
     * this device already existed.
     */
    private suspend fun knowsBaseline(roomId: RoomId, position: StoredReadPosition): Boolean {
        if (position.baselineKnown) return true
        val addedAt = globalEvents.deviceAddedAt(localIdentity.getLocalDeviceId()) ?: return false
        val joinedAt = roomEvents.admissionOf(roomId, localIdentity.getLocalAccountId()) ?: return false
        return messages.findById(joinedAt)?.let { it.payload.createdAt >= addedAt } ?: false
    }

    /** [position] moved on to cover everything [roomId] holds now. */
    private suspend fun coveringAllHeld(roomId: RoomId, position: ReadPosition): ReadPosition {
        val held = messages.findHeldHistory(roomId)
        val tips = walk.withoutAncestors(roomId, position.tips + held.frontier)
        val partial = held.tips.map { it.payload.messageId }.toSet() - tips
        return ReadPosition(tips, partial, holes = if (partial.isEmpty()) emptySet() else held.missing)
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
                val changed = unsentToLinked.getAndUpdate { emptySet() }
                // Taken off first, so that a room read again meanwhile stays owed.
                owed.update { it - changed }
                var sent = false
                var allHaveIt = false
                try {
                    allHaveIt = send(changed, linkedOnly = true)
                    sent = true
                } finally {
                    if (!sent) unsentToLinked.update { it + changed }
                    if (!allHaveIt) owed.update { it + changed }
                }
            }
        }
    }

    private suspend fun sendWholeOnLink() {
        for (signal in deviceLinked) {
            // A device's two links come up one after the other: both are served by one send.
            delay(config.value.readStateSendDelay)
            deviceLinked.tryReceive()
            guard("Sending read state to a device that linked") {
                send(rooms.allChatRoomIds() + positions.positions().keys, linkedOnly = true)
            }
        }
    }

    /** Whether every other device of the account was sent it. */
    private suspend fun send(roomIds: Collection<RoomId>, linkedOnly: Boolean): Boolean {
        val rooms = roomIds.distinct().mapNotNull { room ->
            val stored = positions.position(room)
            val baselineKnown = knowsBaseline(room, stored)
            // Only as many as one payload may carry; the newest were added last. Partial tips say nothing elsewhere.
            stored.position.tips.toList().takeLast(MAX_WIRE_ID_LIST).takeIf { it.isNotEmpty() || baselineKnown }
                ?.let { ReadStatePayload.RoomTips(room, it, baselineKnown) }
        }
        return rooms.chunked(ReadStatePayload.MAX_ROOMS)
            .map { messageCarrier.sendReadState(ReadStatePayload(it), linkedOnly) }
            .all { it }
    }

    private fun <T> CoroutineScope.collecting(flow: Flow<T>, handle: suspend (T) -> Unit): Job =
        // Subscribed when start returns: the router may deliver right after it.
        launch(start = CoroutineStart.UNDISPATCHED) { flow.collect { guard("Following what changes unread messages") { handle(it) } } }

    private suspend fun guard(what: String, block: suspend () -> Unit) {
        guarded(LogComponent.ORCHESTRATOR, LogEvent.READ_STATE_FAILED, "$what failed") { block() }
    }
}
