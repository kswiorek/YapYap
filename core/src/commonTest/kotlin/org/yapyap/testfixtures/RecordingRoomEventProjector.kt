package org.yapyap.testfixtures

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import org.yapyap.orchestrator.dag.RoomCreatedDraft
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
import kotlin.uuid.Uuid

internal enum class RoomWriteKind {
    SPACE_CREATED, ROOM_CREATED, MEMBER_ADD, MEMBER_REMOVE, ADD_ADMIN, REMOVE_ADMIN, MEMBER_INVITE, MEMBER_BAN,
    MEMBER_UNBAN, SET_ACCESS, SETTING, MEMBER_JOIN, SPACE_METADATA, SPACE_ROOM_LINK, SPACE_ROOM_ACCESS,
    SPACE_ROOM_SETTING, SPACE_ROOM_METADATA, ROLE_CREATED, ROLE_METADATA, ROLE_ASSIGN, ROLE_UNASSIGN, ROLE_DELETED,
    PIN, RELATION, ACCOUNT_SETTINGS,
}

/**
 * One room publish: what, where, to whom, citing which control node, and what else it carried. Two writes are equal
 * whatever [id] each got.
 */
internal data class RoomWrite(
    val kind: RoomWriteKind,
    val roomId: RoomId,
    val target: AccountId? = null,
    val cause: MessageId? = null,
    val detail: Any? = null,
) {
    /** The id of the node the publish returned. */
    var id: MessageId = MessageId(Uuid.random())
}

/**
 * [NoopRoomEventProjector] that records each publish in [writes], in order. [onPublish] runs before the write is
 * recorded (throwing there refuses it), [afterPublish] after: a test appends the node or commits the fold there.
 */
internal class RecordingRoomEventProjector : NoopRoomEventProjector() {
    val writes = mutableListOf<RoomWrite>()
    var onPublish: suspend (RoomWrite) -> Unit = {}
    var afterPublish: suspend (RoomWrite) -> Unit = {}

    /** The ids the next created room and space get. */
    var nextRoomId = RoomId(Uuid.random())
    var nextSpaceId = SpaceId(RoomId(Uuid.random()))

    val selfRoomId = RoomId(Uuid.random())

    /** The media of each space metadata write, in order. */
    val spaceMedia = mutableListOf<List<MediaEntry>>()

    override val stateChanges: Flow<RoomStateChange>
        get() = changes
    val changes = MutableSharedFlow<RoomStateChange>(extraBufferCapacity = 8)

    private suspend fun record(
        kind: RoomWriteKind,
        roomId: RoomId,
        target: AccountId? = null,
        cause: MessageId? = null,
        detail: Any? = null,
    ): MessageId {
        val write = RoomWrite(kind, roomId, target, cause, detail)
        onPublish(write)
        writes += write
        afterPublish(write)
        return write.id
    }

    override suspend fun publishRoomCreated(draft: RoomCreatedDraft): RoomId {
        val roomId = nextRoomId
        record(RoomWriteKind.ROOM_CREATED, roomId, detail = draft)
        return roomId
    }

    override suspend fun publishSpaceCreated(name: String): SpaceId {
        val spaceId = nextSpaceId
        record(RoomWriteKind.SPACE_CREATED, spaceId.roomId, detail = name)
        return spaceId
    }

    override suspend fun publishMemberAdd(roomId: RoomId, targetAccountId: AccountId, cause: MessageId?) =
        record(RoomWriteKind.MEMBER_ADD, roomId, targetAccountId, cause)

    /** The detail is the successor. */
    override suspend fun publishMemberRemove(
        roomId: RoomId,
        targetAccountId: AccountId,
        successorAccountId: AccountId?,
        cause: MessageId?,
    ) = record(RoomWriteKind.MEMBER_REMOVE, roomId, targetAccountId, cause, successorAccountId)

    override suspend fun publishAddAdmin(roomId: RoomId, targetAccountId: AccountId, cause: MessageId?) =
        record(RoomWriteKind.ADD_ADMIN, roomId, targetAccountId, cause)

    override suspend fun publishRemoveAdmin(roomId: RoomId, targetAccountId: AccountId, cause: MessageId?) =
        record(RoomWriteKind.REMOVE_ADMIN, roomId, targetAccountId, cause)

    override suspend fun publishMemberInvite(roomId: RoomId, targetAccountId: AccountId, cause: MessageId?) =
        record(RoomWriteKind.MEMBER_INVITE, roomId, targetAccountId, cause)

    override suspend fun publishMemberBan(roomId: RoomId, targetAccountId: AccountId, cause: MessageId?) =
        record(RoomWriteKind.MEMBER_BAN, roomId, targetAccountId, cause)

    override suspend fun publishMemberUnban(roomId: RoomId, targetAccountId: AccountId, cause: MessageId?) =
        record(RoomWriteKind.MEMBER_UNBAN, roomId, targetAccountId, cause)

    override suspend fun publishSetAccess(
        roomId: RoomId,
        targetAccountId: AccountId,
        extraBits: Set<AccessBit>,
        cause: MessageId?,
    ) = record(RoomWriteKind.SET_ACCESS, roomId, targetAccountId, cause, extraBits)

    override suspend fun publishSetting(roomId: RoomId, setting: SettingEntry, cause: MessageId?) =
        record(RoomWriteKind.SETTING, roomId, cause = cause, detail = setting)

    /** The detail is the parents and the candidates. */
    override suspend fun publishMemberJoin(roomId: RoomId, parents: List<MessageId>, candidates: Set<AccountId>) =
        record(RoomWriteKind.MEMBER_JOIN, roomId, detail = parents to candidates)

    override suspend fun publishSpaceMetadata(
        spaceId: SpaceId,
        entries: List<MetadataEntry>,
        media: List<MediaEntry>,
    ): MessageId {
        val id = record(RoomWriteKind.SPACE_METADATA, spaceId.roomId, detail = entries)
        spaceMedia += media
        return id
    }

    override suspend fun publishSpaceRoomLink(spaceId: SpaceId, roomId: RoomId, roomType: RoomType) =
        record(RoomWriteKind.SPACE_ROOM_LINK, spaceId.roomId, detail = roomId to roomType)

    override suspend fun publishSpaceRoomAccess(spaceId: SpaceId, roomId: RoomId, roleId: RoleId, bits: Set<AccessBit>) =
        record(RoomWriteKind.SPACE_ROOM_ACCESS, spaceId.roomId, detail = Triple(roomId, roleId, bits))

    override suspend fun publishSpaceRoomSetting(spaceId: SpaceId, roomId: RoomId, setting: SettingEntry) =
        record(RoomWriteKind.SPACE_ROOM_SETTING, spaceId.roomId, detail = roomId to setting)

    override suspend fun publishSpaceRoomMetadata(
        spaceId: SpaceId,
        roomId: RoomId,
        entries: List<MetadataEntry>,
        media: List<MediaEntry>,
    ) = record(RoomWriteKind.SPACE_ROOM_METADATA, spaceId.roomId, detail = roomId to entries)

    override suspend fun publishRoleCreated(spaceId: SpaceId, roleId: RoleId, entries: List<MetadataEntry>) =
        record(RoomWriteKind.ROLE_CREATED, spaceId.roomId, detail = roleId to entries)

    override suspend fun publishRoleMetadata(spaceId: SpaceId, roleId: RoleId, entries: List<MetadataEntry>) =
        record(RoomWriteKind.ROLE_METADATA, spaceId.roomId, detail = roleId to entries)

    override suspend fun publishRoleAssign(spaceId: SpaceId, account: AccountId, roleId: RoleId) =
        record(RoomWriteKind.ROLE_ASSIGN, spaceId.roomId, account, detail = roleId)

    override suspend fun publishRoleUnassign(spaceId: SpaceId, account: AccountId, roleId: RoleId) =
        record(RoomWriteKind.ROLE_UNASSIGN, spaceId.roomId, account, detail = roleId)

    override suspend fun publishRoleDeleted(spaceId: SpaceId, roleId: RoleId) =
        record(RoomWriteKind.ROLE_DELETED, spaceId.roomId, detail = roleId)

    override suspend fun publishPin(roomId: RoomId, target: MessageId, op: MarkOp) =
        record(RoomWriteKind.PIN, roomId, detail = target to op)

    override suspend fun publishRelation(roomId: RoomId, value: RelationValue) =
        record(RoomWriteKind.RELATION, roomId, detail = value)

    /** The room is [selfRoomId], the detail the settings and whether they are initial. */
    override suspend fun publishAccountSettings(settings: List<AccountSetting>, initial: Boolean) =
        record(RoomWriteKind.ACCOUNT_SETTINGS, selfRoomId, detail = settings to initial)
}
