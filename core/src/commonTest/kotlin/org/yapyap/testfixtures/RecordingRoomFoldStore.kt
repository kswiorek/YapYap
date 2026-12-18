package org.yapyap.testfixtures

import org.yapyap.orchestrator.store.MetadataRepository
import org.yapyap.orchestrator.store.PairRelation
import org.yapyap.orchestrator.store.RoomFoldCommit
import org.yapyap.orchestrator.store.RoomFoldStore
import org.yapyap.orchestrator.store.RoomMember
import org.yapyap.orchestrator.store.RoomSettings
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId

/** The in-memory room-row half of a fold commit; what `DefaultRoomRepository.commitFoldNow` does on a real database. */
internal interface RoomFoldRowsSink {
    suspend fun commitFold(
        roomId: RoomId,
        name: String,
        type: RoomType,
        spaceId: SpaceId?,
        settings: RoomSettings,
        members: Collection<RoomMember>,
        boundaries: Map<Pair<AccountId, AccessBit>, MessageId>,
    )
}

/** A [RoomFoldStore] that writes a commit through the given in-memory fakes, in the order of the real transaction. */
internal class RecordingRoomFoldStore(
    private val rooms: RoomFoldRowsSink,
    private val spaces: FakeSpaceRepository,
    private val metadata: MetadataRepository,
    private val messages: FakeMessageRepository,
) : RoomFoldStore {
    /** The committed `room_relations` rows: a DM's relation, absent for every other room. */
    val relations = mutableMapOf<RoomId, PairRelation>()

    override suspend fun commit(commit: RoomFoldCommit) {
        rooms.commitFold(
            commit.roomId,
            commit.name,
            commit.type,
            commit.spaceId,
            commit.settings,
            commit.members,
            commit.boundaries,
        )
        val relation = commit.relation
        if (relation == null) relations.remove(commit.roomId) else relations[commit.roomId] = relation
        commit.space?.let { space ->
            spaces.replaceCatalog(space.spaceId, space.catalog)
            for (replacement in space.metadata) {
                metadata.replace(replacement.subject, replacement.scopeRoom, replacement.entries, replacement.media)
            }
        }
        for ((verdict, ids) in commit.pinVerdicts) messages.updateAuthorization(ids, verdict)
    }
}
