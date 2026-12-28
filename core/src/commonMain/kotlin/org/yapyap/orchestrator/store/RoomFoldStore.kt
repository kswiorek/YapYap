package org.yapyap.orchestrator.store

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import org.yapyap.orchestrator.dag.MessageAuthorization
import org.yapyap.orchestrator.metadata.MetadataSubject
import org.yapyap.orchestrator.metadata.StoredMediaRef
import org.yapyap.persistence.YapYapDatabase
import org.yapyap.persistence.databaseDispatcher
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId
import org.yapyap.protocol.envelopes.AccountSetting
import org.yapyap.protocol.envelopes.MetadataEntry

/** One subject's metadata as committed: its entries and media, replaced whole and scoped to [scopeRoom]. */
internal data class MetadataReplacement(
    val subject: MetadataSubject,
    val scopeRoom: RoomId,
    val entries: List<MetadataEntry>,
    val media: List<StoredMediaRef>,
)

/** A control room's derived state: the [catalog] of [spaceId] and the metadata of the subjects it governs. */
internal data class SpaceCommit(
    val spaceId: SpaceId,
    val catalog: SpaceCatalog,
    val metadata: List<MetadataReplacement>,
)

/**
 * Everything one room fold writes: the `rooms` row, the members, boundaries and a DM's relation ([DefaultRoomRepository.commitFoldNow]), a
 * control room's [space] state, the self room's [accountSettings], and the pin verdicts ([DefaultMessageRepository.updateAuthorizationNow]) as value to ids.
 */
internal class RoomFoldCommit(
    val roomId: RoomId,
    val name: String,
    val type: RoomType,
    val spaceId: SpaceId?,
    val settings: RoomSettings,
    val members: Collection<RoomMember>,
    val boundaries: Map<Pair<AccountId, AccessBit>, MessageId>,
    /** A `DIRECT` room's relation (`room_relations`); null for every other room. */
    val relation: PairRelation?,
    /** The settings in the local account's self room (`account_settings`); null for every other room. */
    val accountSettings: List<AccountSetting>? = null,
    val space: SpaceCommit?,
    val pinVerdicts: Map<MessageAuthorization, List<MessageId>>,
)

/**
 * The room projector's single write port: one fold's output lands in ONE database transaction, so a reader
 * never sees new members with an old catalog or stale pin verdicts (docs/history/spaces/plan-C.md C1.6). Each table is
 * still written by its owning repository's queries.
 */
internal interface RoomFoldStore {
    suspend fun commit(commit: RoomFoldCommit)
}

internal class DefaultRoomFoldStore(
    private val database: YapYapDatabase,
    private val rooms: DefaultRoomRepository,
    private val spaces: DefaultSpaceRepository,
    private val metadata: DefaultMetadataRepository,
    private val messages: DefaultMessageRepository,
    private val accountSettings: DefaultAccountSettingsStore,
    private val dbDispatcher: CoroutineDispatcher = databaseDispatcher,
) : RoomFoldStore {
    override suspend fun commit(commit: RoomFoldCommit) {
        withContext(dbDispatcher) {
            database.transaction {
                rooms.commitFoldNow(
                    commit.roomId,
                    commit.name,
                    commit.type,
                    commit.spaceId,
                    commit.settings,
                    commit.members,
                    commit.boundaries,
                    commit.relation,
                )
                commit.space?.let { space ->
                    spaces.replaceCatalogNow(space.spaceId, space.catalog)
                    for (replacement in space.metadata) {
                        metadata.replaceNow(
                            replacement.subject,
                            replacement.scopeRoom,
                            replacement.entries,
                            replacement.media,
                        )
                    }
                }
                commit.accountSettings?.let(accountSettings::replaceNow)
                for ((verdict, ids) in commit.pinVerdicts) messages.updateAuthorizationNow(ids, verdict)
            }
        }
    }
}
