package org.yapyap.routing.store

import org.yapyap.protocol.ContentId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.PacketNackReason
import kotlin.time.Instant
import kotlin.uuid.Uuid

internal interface PacketDeduplicator {
    /**
     * Marks packet as seen and returns whether it is first time seen.
     */
    suspend fun firstSeen(packetId: Uuid, sourceDeviceId: PeerId, receivedAt: Instant): Boolean

    suspend fun clearPacket(packetId: Uuid, sourceDeviceId: PeerId)

    suspend fun markNacked(packetId: Uuid, sourceDeviceId: PeerId, nackReason: PacketNackReason)

    suspend fun getNackReason(packetId: Uuid, sourceDeviceId: PeerId): PacketNackReason?

    /** Notes that the packet's content, [contentId], was opened here. Gone with the packet ([clearPacket], [prune]). */
    suspend fun markOpened(packetId: Uuid, sourceDeviceId: PeerId, contentId: ContentId)

    /** Whether a packet with this content was opened here before, whoever it came from. */
    suspend fun wasOpened(contentId: ContentId): Boolean

    suspend fun prune(receivedBefore: Instant)
}