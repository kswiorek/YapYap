package org.yapyap.orchestrator.file

import org.yapyap.crypto.identity.LocalIdentity
import org.yapyap.orchestrator.store.RoomRepository
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.MediaEntry
import org.yapyap.protocol.envelopes.MetadataBounds

/**
 * The push leg of hot media (decision I4): after a metadata publish, offers each hot image
 * ([MetadataBounds.HOT_MEDIA_KEYS]) to the other active members of the scope room. Only the entries of
 * the publish are pushed, so it is latest-only by construction; the pull leg of
 * [DefaultFilePullCoordinator] covers a push that fails.
 */
internal class MediaPush(
    private val outgoingAttachments: OutgoingAttachments,
    private val rooms: RoomRepository,
    private val localIdentity: LocalIdentity,
) {
    suspend fun pushHot(scopeRoom: RoomId, media: List<MediaEntry>) {
        val refs = media.filter { it.key in MetadataBounds.HOT_MEDIA_KEYS }.mapNotNull { it.ref }
        if (refs.isEmpty()) return
        val own = localIdentity.getLocalAccountId()
        val members = rooms.membersOfRoom(scopeRoom).filterNot { it == own }
        outgoingAttachments.startPushes(refs.map { it.fileId }, members)
    }
}
