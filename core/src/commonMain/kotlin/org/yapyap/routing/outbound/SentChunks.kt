package org.yapyap.routing.outbound

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.yapyap.protocol.PeerId
import org.yapyap.routing.router.RouterTransport
import org.yapyap.routing.store.OutboxTag
import kotlin.time.Duration
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * The file chunks on their way over a link and not confirmed yet, and when each may go out again
 * (docs/modules/file/design.md §6.2). A link delivers in order, so on a link that still confirms chunks an
 * unconfirmed one is only waiting its turn: sending it again adds to what it is waiting behind. It is taken for lost,
 * or held back by its receiver, once a chunk sent after it was confirmed, or once the link confirms nothing.
 *
 * In memory: after a restart the links are new, and every queued chunk goes out on them.
 */
internal class SentChunks {
    private data class Link(val peer: PeerId, val transport: RouterTransport)

    private class Sent(val link: Link, val tag: OutboxTag?, val order: Long, var sentAt: Instant) {
        /** When a chunk sent after this one was first confirmed. */
        var overtakenAt: Instant? = null
    }

    private val lock = Mutex()
    private val chunks = mutableMapOf<Uuid, Sent>()
    private val lastConfirmedAt = mutableMapOf<Link, Instant>()
    private var sends = 0L

    /** [packetId] starts out over [transport]; before the send, which its confirmation can outrun. */
    suspend fun sending(packetId: Uuid, peer: PeerId, transport: RouterTransport, tag: OutboxTag?, now: Instant) =
        lock.withLock { chunks[packetId] = Sent(Link(peer, transport), tag, sends++, now) }

    /** The link took all of [packetId], which a slow one does long after [sending]. */
    suspend fun sent(packetId: Uuid, now: Instant) {
        lock.withLock { chunks[packetId]?.sentAt = now }
    }

    /** [packetId] was not sent after all, or left the outbox unconfirmed. */
    suspend fun forget(packetId: Uuid) {
        lock.withLock { chunks -= packetId }
    }

    suspend fun forgetTagged(tag: OutboxTag) {
        lock.withLock { chunks.values.removeAll { it.tag == tag } }
    }

    /** The link to [peer] over [transport] is a new one: what the old one carried and nobody confirmed is lost. */
    suspend fun linkReplaced(peer: PeerId, transport: RouterTransport) = lock.withLock {
        val link = Link(peer, transport)
        chunks.values.removeAll { it.link == link }
        lastConfirmedAt -= link
    }

    suspend fun confirmed(packetId: Uuid, now: Instant) = lock.withLock {
        val confirmed = chunks.remove(packetId) ?: return@withLock
        lastConfirmedAt[confirmed.link] = now
        chunks.values
            .filter { it.link == confirmed.link && it.order < confirmed.order && it.overtakenAt == null }
            .forEach { it.overtakenAt = now }
    }

    /**
     * Until when [packetId] is still taken to be on its way, given the [links] open to its peer: [patience] after it
     * was overtaken, or after its link last confirmed anything. Null when it may go out now.
     */
    suspend fun onItsWayUntil(
        packetId: Uuid,
        links: Set<RouterTransport>,
        patience: Duration,
        now: Instant,
    ): Instant? = lock.withLock {
        val sent = chunks[packetId]?.takeIf { it.link.transport in links } ?: return@withLock null
        val lastSign = sent.overtakenAt ?: maxOf(sent.sentAt, lastConfirmedAt[sent.link] ?: sent.sentAt)
        (lastSign + patience).takeIf { it > now }
    }
}
