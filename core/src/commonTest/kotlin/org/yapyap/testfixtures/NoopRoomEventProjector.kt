package org.yapyap.testfixtures

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import org.yapyap.orchestrator.dag.RoomCreatedDraft
import org.yapyap.orchestrator.fold.room.PublishedJoin
import org.yapyap.orchestrator.fold.room.RoomEventProjector
import org.yapyap.orchestrator.fold.room.RoomStateChange
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoleId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId
import org.yapyap.protocol.envelopes.AccountSetting
import org.yapyap.protocol.envelopes.MarkOp
import org.yapyap.protocol.envelopes.MediaEntry
import org.yapyap.protocol.envelopes.MetadataEntry
import org.yapyap.protocol.envelopes.RelationValue
import org.yapyap.protocol.envelopes.SettingEntry

/** A [RoomEventProjector] that emits nothing and refuses every publish; tests override the one call they exercise. */
internal open class NoopRoomEventProjector : RoomEventProjector {
    override val stateChanges: Flow<RoomStateChange> = emptyFlow()
    override val publishedJoins: Flow<PublishedJoin> = emptyFlow()
    override suspend fun admissionOf(roomId: RoomId, account: AccountId): MessageId? = null
    override fun start(scope: CoroutineScope, onBootProgress: (done: Int, total: Int) -> Unit) = Unit
    override suspend fun stop() = Unit
    override suspend fun publishRoomCreated(draft: RoomCreatedDraft): RoomId = error(UNUSED)
    override suspend fun publishSpaceCreated(name: String): SpaceId = error(UNUSED)
    override suspend fun publishMemberAdd(roomId: RoomId, targetAccountId: AccountId, cause: MessageId?): MessageId =
        error(UNUSED)

    override suspend fun publishMemberRemove(
        roomId: RoomId,
        targetAccountId: AccountId,
        successorAccountId: AccountId?,
        cause: MessageId?,
    ): MessageId = error(UNUSED)

    override suspend fun publishAddAdmin(roomId: RoomId, targetAccountId: AccountId, cause: MessageId?): MessageId =
        error(UNUSED)

    override suspend fun publishRemoveAdmin(roomId: RoomId, targetAccountId: AccountId, cause: MessageId?): MessageId =
        error(UNUSED)

    override suspend fun publishMemberInvite(roomId: RoomId, targetAccountId: AccountId, cause: MessageId?): MessageId =
        error(UNUSED)

    override suspend fun publishMemberBan(roomId: RoomId, targetAccountId: AccountId, cause: MessageId?): MessageId =
        error(UNUSED)

    override suspend fun publishMemberUnban(roomId: RoomId, targetAccountId: AccountId, cause: MessageId?): MessageId =
        error(UNUSED)

    override suspend fun publishSetAccess(
        roomId: RoomId,
        targetAccountId: AccountId,
        extraBits: Set<AccessBit>,
        cause: MessageId?,
    ): MessageId = error(UNUSED)

    override suspend fun publishSetting(roomId: RoomId, setting: SettingEntry, cause: MessageId?): MessageId =
        error(UNUSED)

    override suspend fun publishMemberJoin(
        roomId: RoomId,
        parents: List<MessageId>,
        candidates: Set<AccountId>,
    ): MessageId = error(UNUSED)

    override suspend fun publishSpaceMetadata(
        spaceId: SpaceId,
        entries: List<MetadataEntry>,
        media: List<MediaEntry>,
    ): MessageId = error(UNUSED)

    override suspend fun publishSpaceRoomLink(spaceId: SpaceId, roomId: RoomId, roomType: RoomType): MessageId =
        error(UNUSED)

    override suspend fun publishSpaceRoomAccess(
        spaceId: SpaceId,
        roomId: RoomId,
        roleId: RoleId,
        bits: Set<AccessBit>,
    ): MessageId = error(UNUSED)

    override suspend fun publishSpaceRoomSetting(spaceId: SpaceId, roomId: RoomId, setting: SettingEntry): MessageId =
        error(UNUSED)

    override suspend fun publishRoleCreated(spaceId: SpaceId, roleId: RoleId, entries: List<MetadataEntry>): MessageId =
        error(UNUSED)

    override suspend fun publishRoleMetadata(
        spaceId: SpaceId,
        roleId: RoleId,
        entries: List<MetadataEntry>
    ): MessageId =
        error(UNUSED)

    override suspend fun publishRoleAssign(spaceId: SpaceId, account: AccountId, roleId: RoleId): MessageId =
        error(UNUSED)

    override suspend fun publishRoleUnassign(spaceId: SpaceId, account: AccountId, roleId: RoleId): MessageId =
        error(UNUSED)

    override suspend fun publishRoleDeleted(spaceId: SpaceId, roleId: RoleId): MessageId = error(UNUSED)

    override suspend fun publishSpaceRoomMetadata(
        spaceId: SpaceId,
        roomId: RoomId,
        entries: List<MetadataEntry>,
        media: List<MediaEntry>,
    ): MessageId = error(UNUSED)

    override suspend fun publishPin(roomId: RoomId, target: MessageId, op: MarkOp): MessageId = error(UNUSED)

    override suspend fun publishRelation(roomId: RoomId, value: RelationValue): MessageId = error(UNUSED)

    override suspend fun publishAccountSettings(settings: List<AccountSetting>, initial: Boolean): MessageId = error(UNUSED)

    override suspend fun ensureDerivedRoom(roomId: RoomId) = Unit

    private companion object {
        const val UNUSED = "not used"
    }
}
