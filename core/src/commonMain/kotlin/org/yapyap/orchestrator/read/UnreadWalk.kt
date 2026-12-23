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
     * before [readBefore] counts, whatever its place in the history. A walk that hits its bound calls everything it
     * has not found covered unread.
     */
    suspend fun unread(roomId: RoomId, read: ReadPosition, readBefore: Instant?): List<StoredMessage> {
        val queue = WalkQueue(roomId)
        val covered = HashSet(read.tips)
        val reached = HashSet<MessageId>()
        messages.findHeldTips(roomId).forEach { queue.add(it) }
        read.tips.forEach { queue.add(it) }

        val unread = LinkedHashMap<MessageId, StoredMessage>()
        val slack = config.value.deliveryClockSkewSlack
        var visits = 0
        while (visits++ < config.value.unreadMaxWalk) {
            val next = queue.newest() ?: break
            if (queue.all { it in covered }) {
                // Only read history is left: it matters as long as it can still reach something found unread.
                val oldestUnread = unread.values.minOfOrNull { it.payload.createdAt } ?: break
                if (next.payload.createdAt < oldestUnread - slack) break
            }
            queue.remove(next)
            val id = next.payload.messageId
            if (id in covered) {
                unread.remove(id)
                // A parent dated after its child was visited already, and is visited again to correct it.
                next.payload.prevIds.forEach { parent -> if (covered.add(parent)) queue.add(parent) }
            } else if (readBefore == null || next.payload.createdAt >= readBefore) {
                if (id !in read.single) unread[id] = next
                next.payload.prevIds.forEach { parent -> if (reached.add(parent)) queue.add(parent) }
            }
        }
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

        fun oldestCreatedAt(): Instant? = waiting.values.minOfOrNull { it.payload.createdAt }

        fun remove(message: StoredMessage) {
            waiting.remove(message.payload.messageId)
        }

        fun all(predicate: (MessageId) -> Boolean): Boolean = waiting.keys.all(predicate)
    }
}
