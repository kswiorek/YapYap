package org.yapyap.orchestrator.file

import org.yapyap.crypto.identity.LocalIdentity
import org.yapyap.orchestrator.metadata.MetadataSubject
import org.yapyap.orchestrator.store.MessageRepository
import org.yapyap.orchestrator.store.MetadataReader
import org.yapyap.orchestrator.store.RoomRepository
import org.yapyap.orchestrator.sync.RoomVisibility
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.FileId
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.routing.file.port.FileCoverage
import org.yapyap.routing.file.port.FileRequestSource

/**
 * What routing asks the orchestrator about a file it requests or serves (design §9): held
 * coverage (from the receive engine), candidate accounts, total bytes, and the serve gate. Reads
 * only, so it is built before the router. Errors propagate: routing's callers already handle
 * them (the candidate core logs and backs off; the fetch maps unexpected failures to
 * unanswered). No catch-and-default here.
 *
 * A file has two owners. A message attachment is served to whoever may see one of its messages. A
 * metadata media ref ([media]) is served to every ACTIVE member of the room the ref was written under
 * (decision I2): the owner-scoped leg, which a global avatar opens to all chain members. Both legs
 * need the descriptor HELD.
 */
internal class DefaultFileRequestSource(
    private val messages: MessageRepository,
    private val visibility: RoomVisibility,
    private val receives: FileReceiveReader,
    private val descriptors: FileDescriptorReader,
    private val localIdentity: LocalIdentity,
    private val coverage: FileCoverageReader,
    private val media: MetadataReader,
    private val rooms: RoomRepository,
) : FileRequestSource {
    override suspend fun heldCoverage(fileId: FileId): FileCoverage? = coverage.heldCoverage(fileId)

    override suspend fun requestCandidates(fileId: FileId): List<AccountId> {
        val own = localIdentity.getLocalAccountId()
        val mediaRows = media.mediaByFile(fileId)
        val subjects = mediaRows.mapNotNull { (it.subject as? MetadataSubject.Account)?.accountId }
        val scopeMembers = mediaRows.flatMap { rooms.membersOfRoom(it.scopeRoom) }
        return (subjects + messages.findFileSenders(fileId) + scopeMembers).distinct().filterNot { it == own } + own
    }

    override suspend fun canServe(fileId: FileId, requester: AccountId): Boolean {
        val descriptor = descriptors.findById(fileId) ?: return false
        if (descriptor.status != FileDescriptorStatus.HELD) return false
        val messageIds = messages.findMessageIdsByFileId(fileId)
        for (messageId in messageIds) {
            if (visibility.isVisible(messageId, requester)) return true
        }
        return media.mediaByFile(fileId).any {
            rooms.memberRowOf(it.scopeRoom, requester)?.status == RoomMemberStatus.ACTIVE
        }
    }

    override suspend fun requestTotalBytes(fileId: FileId): Long? =
        messages.findFileAttachment(fileId)?.totalBytes
            ?: receives.find(fileId)?.manifest?.totalBytes
            ?: media.mediaByFile(fileId).firstOrNull()?.ref?.totalBytes
}
