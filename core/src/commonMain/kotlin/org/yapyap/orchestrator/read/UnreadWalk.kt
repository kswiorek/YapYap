package org.yapyap.orchestrator.read

import kotlinx.coroutines.flow.StateFlow
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.runtime.message.ReadPosition
import org.yapyap.orchestrator.store.MessageRepository
import org.yapyap.orchestrator.store.StoredMessage
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import kotlin.time.Instant

/**
 * Walks a room's history from its newest messages down, telling what a read position covers from what it doesn't. Both
 * walks visit messages newest first and stop once nothing further down can change the answer, allowing
 * [OrchestratorConfig.deliveryClockSkewSlack] for authors' clocks, or after [OrchestratorConfig.unreadMaxWalk] messages.
 */
internal class UnreadWalk(
    private val messages: MessageRepository,
    private val config: StateFlow<OrchestratorConfig>,
) {
    /**
     * The held nodes of [roomId], of every kind and author, that [read] doesn't cover, oldest first. Nothing written
     * before [readBefore] counts, whatever its place in the history. When the walk hits its bound, what it still had to
     * visit and has not found covered counts too.
     */
    suspend fun unread(roomId: RoomId, read: ReadPosition, readBefore: Instant?): List<StoredMessage> {
        val queue = WalkQueue(roomId)
        // Covered with everything before it, or with everything before it but what lies past a hole.
        val whole = HashSet(read.tips)
        val partly = HashSet(read.partial)
        fun covered(id: MessageId) = id in whole || id in partly
        val reached = HashSet<MessageId>()
        messages.findHeldHistory(roomId).tips.forEach { queue.add(it) }
        // A hole that arrived meanwhile lies behind messages that are read, where nothing else would look for it.
        (read.tips + read.partial + read.holes).forEach { queue.add(it) }

        val unread = LinkedHashMap<MessageId, StoredMessage>()
        fun count(message: StoredMessage) {
            if (readBefore == null || message.payload.createdAt >= readBefore) unread[message.payload.messageId] = message
        }

        val slack = config.value.deliveryClockSkewSlack
        repeat(config.value.unreadMaxWalk) {
            val next = queue.newest()
            val oldestUnread = unread.values.minOfOrNull { it.payload.createdAt }
            // Only read history is left: it matters as long as it can still reach something found unread.
            val done = next == null || queue.all(::covered) &&
                    (oldestUnread == null || next.payload.createdAt < oldestUnread - slack)
            if (next == null || done) return unread.values.sortedBy { it.cursor }
            queue.remove(next)
            val id = next.payload.messageId
            val parents = next.payload.prevIds
            // A parent dated after its child was visited already, and is visited again to correct it.
            when {
                id in whole -> parents.forEach { if (whole.add(it)) queue.add(it) }
                id in partly -> parents.forEach { if (it !in read.holes && partly.add(it)) queue.add(it) }
                readBefore == null || next.payload.createdAt >= readBefore ->
                    parents.forEach { if (reached.add(it)) queue.add(it) }
            }
            if (covered(id)) unread.remove(id) else count(next)
        }
        queue.rest().filterNot { covered(it.payload.messageId) }.forEach(::count)
        return unread.values.sortedBy { it.cursor }
    }

    /** [tips] without the held ones that another held tip descends from; one that isn't held can't be placed and stays. */
    suspend fun withoutAncestors(roomId: RoomId, tips: Set<MessageId>): Set<MessageId> {
        if (tips.size < 2) return tips
        val queue = WalkQueue(roomId)
        tips.forEach { queue.add(it) }
        val floor = (queue.oldestCreatedAt() ?: return tips) - config.value.deliveryClockSkewSlack
        val ancestors = HashSet<MessageId>()
        var visits = 0
        while (visits++ < config.value.unreadMaxWalk) {
            val next = queue.newest() ?: break
            queue.remove(next)
            if (next.payload.createdAt < floor) break
            next.payload.prevIds.forEach { parent ->
                if (ancestors.add(parent) && parent !in tips) queue.add(parent)
            }
        }
        return tips - ancestors
    }

    /** The messages still to visit. Small, since it is only as long as the history is wide. */
    private inner class WalkQueue(private val roomId: RoomId) {
        private val waiting = LinkedHashMap<MessageId, StoredMessage>()

        /** Adds [id] when it is held; a message of another room is no part of this history. */
        suspend fun add(id: MessageId) {
            if (id !in waiting) messages.findById(id)?.let { add(it) }
        }

        fun add(message: StoredMessage) {
            if (message.payload.roomId == roomId) waiting[message.payload.messageId] = message
        }

        fun newest(): StoredMessage? = waiting.values.maxByOrNull { it.cursor }

        fun rest(): Collection<StoredMessage> = waiting.values

        fun oldestCreatedAt(): Instant? = waiting.values.minOfOrNull { it.payload.createdAt }

        fun remove(message: StoredMessage) {
            waiting.remove(message.payload.messageId)
        }

        fun all(predicate: (MessageId) -> Boolean): Boolean = waiting.keys.all(predicate)
    }
}
