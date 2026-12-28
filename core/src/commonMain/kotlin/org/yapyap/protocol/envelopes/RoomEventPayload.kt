package org.yapyap.protocol.envelopes

import org.yapyap.protocol.AccessBits
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.ByteReader
import org.yapyap.protocol.ByteWriter
import org.yapyap.protocol.DagPayloadType
import org.yapyap.protocol.MAX_ACCESS_BIT_BYTES
import org.yapyap.protocol.MAX_ROOM_CREATED_MEMBERS
import org.yapyap.protocol.MAX_WIRE_ID_LIST
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoleId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId
import kotlin.uuid.Uuid

/**
 * Typed room-membership event carried inside [DagPayload.RoomEvent.eventBytes].
 *
 * Two-level dispatch mirrors BinaryEnvelope → DagPayload → RoomEventPayload:
 * [DagPayloadType.ROOM_EVENT] selects the DAG node type, [RoomEventKind] selects the event.
 *
 * Authorship is the outer [DagPayload] layer alone (`authorSignature` over the whole
 * node, verified by `classifyMessageAuthorship`): unlike `GlobalEventPayload.AddDevice`
 * there is no inner binding signature here. The codec transports the
 * `MemberRemove.successorAccountId` handover field verbatim — shape validation
 * (owner-only, self-leave-only, member-successor) belongs to the room fold, never the codec.
 *
 * A kind byte this version does not know decodes to [Unknown] instead of failing. Every known
 * body ends in an optional [WireExtensions] block, left out when empty.
 */
internal sealed interface RoomEventPayload {
    fun encode(): ByteArray

    /**
     * Genesis content of a chat room or space control room. Only a node with `prevIds == []` may carry
     * this; only a node whose `roomId` matches the genesis derivation may land it (both
     * enforced at ingest, not here). The genesis author becomes owner by definition, unless [owner]
     * names another initial member. An empty [roomName] means the room is unnamed (the GUI renders
     * participant names instead); it travels verbatim and is never invented by the backend.
     *
     * Member-list targets are ungated in the fold; rows for still-unknown accounts
     * are deferred at projection time.
     *
     * The optional [spaceId] names the space this room belongs to (creator-declared,
     * immutable: a room never moves between spaces). The fold never validates or
     * consumes it — like member-list targets, an unknown space is ungated in the
     * fold and resolved at projection time. Null for a standalone room.
     *
     * [settings] are the room's initial settings and [bans] its initial ban list; the fold seeds both
     * from genesis.
     */
    data class RoomCreated(
        val initialMemberIds: List<AccountId>,
        val roomName: String,
        val roomType: RoomType,
        val spaceId: SpaceId?,
        /** The room's owner; null means the genesis author. */
        val owner: AccountId? = null,
        val settings: List<SettingEntry> = emptyList(),
        val bans: List<AccountId> = emptyList(),
        /** Fields from a newer writer that this version does not know, kept so the event encodes back unchanged. */
        val unknownExtensions: List<WireExtension> = emptyList(),
    ) : RoomEventPayload {
        val kind: RoomEventKind = RoomEventKind.ROOM_CREATED

        init {
            require(roomType != RoomType.GLOBAL_CONTROL) { "chat rooms must not use GLOBAL_CONTROL" }
            require(roomType != RoomType.UNKNOWN) { "room type UNKNOWN is local-only" }
            require(roomType != RoomType.SELF) { "a self room is created by SelfRoomCreated" }
            require(initialMemberIds.size <= MAX_ROOM_CREATED_MEMBERS) {
                "a room starts with at most $MAX_ROOM_CREATED_MEMBERS members"
            }
            require(bans.size <= MAX_WIRE_ID_LIST) { "a room starts with at most $MAX_WIRE_ID_LIST bans" }
            require(unknownExtensions.none { it.tag in KNOWN_TAGS }) { "unknown extension uses a known tag" }
        }

        override fun encode(): ByteArray {
            require(roomType != RoomType.UNSUPPORTED) { "room type UNSUPPORTED is local-only and never written" }
            val writer = ByteWriter(64 + roomName.length + initialMemberIds.size * 40)
            writer.writeByte(kind.wireValue)
            writer.writeInt(initialMemberIds.size)
            initialMemberIds.forEach { writer.writeString(it.id) }
            writer.writeString(roomName)
            writer.writeByte(roomType.wireValue)
            writer.writeNullableUuid(spaceId?.roomId?.value)
            WireExtensions.writeTrailing(writer, knownExtensions(), unknownExtensions)
            return writer.toByteArray()
        }

        private fun knownExtensions(): List<WireExtension> = listOfNotNull(
            owner?.let { WireExtension(TAG_OWNER, ByteWriter(32).also { w -> w.writeString(it.id) }.toByteArray()) },
            settings.takeIf { it.isNotEmpty() }?.let {
                val writer = ByteWriter(16 * it.size)
                writeSettings(writer, it)
                WireExtension(TAG_SETTINGS, writer.toByteArray())
            },
            bans.takeIf { it.isNotEmpty() }?.let {
                val writer = ByteWriter(32 * it.size)
                writer.writeInt(it.size)
                it.forEach { account -> writer.writeString(account.id) }
                WireExtension(TAG_BANS, writer.toByteArray())
            },
        )

        companion object {
            const val TAG_OWNER: Int = 1
            const val TAG_SETTINGS: Int = 2
            const val TAG_BANS: Int = 3
            private val KNOWN_TAGS = setOf(TAG_OWNER, TAG_SETTINGS, TAG_BANS)

            fun decode(bytes: ByteArray): RoomCreated {
                val reader = ByteReader(bytes)
                requireKind(reader, RoomEventKind.ROOM_CREATED)
                val members = List(reader.readCount(MAX_ROOM_CREATED_MEMBERS, 2)) { AccountId(reader.readString()) }
                val roomName = reader.readString()
                val roomType = RoomType.fromWireValue(reader.readByte())
                val spaceId = reader.readNullableUuid()?.let { SpaceId(RoomId(it)) }
                val extensions = WireExtensions.readTrailing(reader)
                reader.requireFullyRead()
                val byTag = extensions.associateBy { it.tag }
                return RoomCreated(
                    initialMemberIds = members,
                    roomName = roomName,
                    roomType = roomType,
                    spaceId = spaceId,
                    owner = byTag[TAG_OWNER]?.let { entry ->
                        val value = ByteReader(entry.value)
                        AccountId(value.readString()).also { value.requireFullyRead() }
                    },
                    settings = byTag[TAG_SETTINGS]?.let { entry ->
                        val value = ByteReader(entry.value)
                        readSettings(value).also { value.requireFullyRead() }
                    }.orEmpty(),
                    bans = byTag[TAG_BANS]?.let { entry ->
                        val value = ByteReader(entry.value)
                        List(value.readCount(MAX_WIRE_ID_LIST, 2)) { AccountId(value.readString()) }
                            .also { value.requireFullyRead() }
                    }.orEmpty(),
                    unknownExtensions = extensions.filter { it.tag !in KNOWN_TAGS },
                )
            }
        }
    }

    /**
     * Adds [targetAccountId] as `MEMBER`. Admin-gated at fold position (seal-subject).
     */
    data class MemberAdd(
        val targetAccountId: AccountId,
        /** The control node this event executes or answers, or null; the reconciler's stale-view check reads it. */
        val cause: MessageId? = null,
        /** Fields from a newer writer that this version does not know, kept so the event encodes back unchanged. */
        val unknownExtensions: List<WireExtension> = emptyList(),
    ) : RoomEventPayload {
        val kind: RoomEventKind = RoomEventKind.MEMBER_ADD

        init {
            require(unknownExtensions.none { it.tag == TAG_CAUSE }) { "unknown extension uses a known tag" }
        }

        override fun encode(): ByteArray {
            val writer = ByteWriter(64)
            writer.writeByte(kind.wireValue)
            writer.writeString(targetAccountId.id)
            WireExtensions.writeTrailing(writer, causeExtensions(cause), unknownExtensions)
            return writer.toByteArray()
        }

        companion object {
            fun decode(bytes: ByteArray): MemberAdd {
                val reader = ByteReader(bytes)
                requireKind(reader, RoomEventKind.MEMBER_ADD)
                val targetAccountId = AccountId(reader.readString())
                val extensions = WireExtensions.readTrailing(reader)
                reader.requireFullyRead()
                return MemberAdd(targetAccountId, readCause(extensions), withoutCause(extensions))
            }
        }
    }

    /**
     * Removes [targetAccountId]. Admin-gated for others (owner irrevocable);
     * own-account leave always allowed; the owner's own leave is the handover and
     * additionally carries [successorAccountId] (honored only in that shape).
     * The codec never validates the shape — the fold ignores malformed uses whole.
     */
    data class MemberRemove(
        val targetAccountId: AccountId,
        val successorAccountId: AccountId?,
        /** The control node this event executes or answers, or null; the reconciler's stale-view check reads it. */
        val cause: MessageId? = null,
        /** Fields from a newer writer that this version does not know, kept so the event encodes back unchanged. */
        val unknownExtensions: List<WireExtension> = emptyList(),
    ) : RoomEventPayload {
        val kind: RoomEventKind = RoomEventKind.MEMBER_REMOVE

        init {
            require(unknownExtensions.none { it.tag == TAG_CAUSE }) { "unknown extension uses a known tag" }
        }

        override fun encode(): ByteArray {
            val writer = ByteWriter(96)
            writer.writeByte(kind.wireValue)
            writer.writeString(targetAccountId.id)
            writer.writeNullableString(successorAccountId?.id)
            WireExtensions.writeTrailing(writer, causeExtensions(cause), unknownExtensions)
            return writer.toByteArray()
        }

        companion object {
            fun decode(bytes: ByteArray): MemberRemove {
                val reader = ByteReader(bytes)
                requireKind(reader, RoomEventKind.MEMBER_REMOVE)
                val targetAccountId = AccountId(reader.readString())
                val successorAccountId = reader.readNullableString()?.let(::AccountId)
                val extensions = WireExtensions.readTrailing(reader)
                reader.requireFullyRead()
                return MemberRemove(
                    targetAccountId,
                    successorAccountId,
                    readCause(extensions),
                    withoutCause(extensions)
                )
            }
        }
    }

    /**
     * Grants admin to [targetAccountId]. Admin-gated at fold position (seal-subject).
     */
    data class AddAdmin(
        val targetAccountId: AccountId,
        /** The control node this event executes or answers, or null; the reconciler's stale-view check reads it. */
        val cause: MessageId? = null,
        /** Fields from a newer writer that this version does not know, kept so the event encodes back unchanged. */
        val unknownExtensions: List<WireExtension> = emptyList(),
    ) : RoomEventPayload {
        val kind: RoomEventKind = RoomEventKind.ADD_ADMIN

        init {
            require(unknownExtensions.none { it.tag == TAG_CAUSE }) { "unknown extension uses a known tag" }
        }

        override fun encode(): ByteArray {
            val writer = ByteWriter(64)
            writer.writeByte(kind.wireValue)
            writer.writeString(targetAccountId.id)
            WireExtensions.writeTrailing(writer, causeExtensions(cause), unknownExtensions)
            return writer.toByteArray()
        }

        companion object {
            fun decode(bytes: ByteArray): AddAdmin {
                val reader = ByteReader(bytes)
                requireKind(reader, RoomEventKind.ADD_ADMIN)
                val targetAccountId = AccountId(reader.readString())
                val extensions = WireExtensions.readTrailing(reader)
                reader.requireFullyRead()
                return AddAdmin(targetAccountId, readCause(extensions), withoutCause(extensions))
            }
        }
    }

    /**
     * Revokes admin from [targetAccountId]; same authorization as [AddAdmin]; owner irrevocable.
     */
    data class RemoveAdmin(
        val targetAccountId: AccountId,
        /** The control node this event executes or answers, or null; the reconciler's stale-view check reads it. */
        val cause: MessageId? = null,
        /** Fields from a newer writer that this version does not know, kept so the event encodes back unchanged. */
        val unknownExtensions: List<WireExtension> = emptyList(),
    ) : RoomEventPayload {
        val kind: RoomEventKind = RoomEventKind.REMOVE_ADMIN

        init {
            require(unknownExtensions.none { it.tag == TAG_CAUSE }) { "unknown extension uses a known tag" }
        }

        override fun encode(): ByteArray {
            val writer = ByteWriter(64)
            writer.writeByte(kind.wireValue)
            writer.writeString(targetAccountId.id)
            WireExtensions.writeTrailing(writer, causeExtensions(cause), unknownExtensions)
            return writer.toByteArray()
        }

        companion object {
            fun decode(bytes: ByteArray): RemoveAdmin {
                val reader = ByteReader(bytes)
                requireKind(reader, RoomEventKind.REMOVE_ADMIN)
                val targetAccountId = AccountId(reader.readString())
                val extensions = WireExtensions.readTrailing(reader)
                reader.requireFullyRead()
                return RemoveAdmin(targetAccountId, readCause(extensions), withoutCause(extensions))
            }
        }
    }

    /**
     * Invites [targetAccountId] (status `INVITED`, no access yet). Admin-gated; ignored for a banned or active target.
     */
    data class MemberInvite(
        val targetAccountId: AccountId,
        /** The control node this event executes or answers, or null; the reconciler's stale-view check reads it. */
        val cause: MessageId? = null,
        /** Fields from a newer writer that this version does not know, kept so the event encodes back unchanged. */
        val unknownExtensions: List<WireExtension> = emptyList(),
    ) : RoomEventPayload {
        val kind: RoomEventKind = RoomEventKind.MEMBER_INVITE

        init {
            require(unknownExtensions.none { it.tag == TAG_CAUSE }) { "unknown extension uses a known tag" }
        }

        override fun encode(): ByteArray {
            val writer = ByteWriter(64)
            writer.writeByte(kind.wireValue)
            writer.writeString(targetAccountId.id)
            WireExtensions.writeTrailing(writer, causeExtensions(cause), unknownExtensions)
            return writer.toByteArray()
        }

        companion object {
            fun decode(bytes: ByteArray): MemberInvite {
                val reader = ByteReader(bytes)
                requireKind(reader, RoomEventKind.MEMBER_INVITE)
                val targetAccountId = AccountId(reader.readString())
                val extensions = WireExtensions.readTrailing(reader)
                reader.requireFullyRead()
                return MemberInvite(targetAccountId, readCause(extensions), withoutCause(extensions))
            }
        }
    }

    /**
     * The author joins the room. Valid for an open room, or for an author who is `INVITED`; never for a banned author.
     */
    data class MemberJoin(
        /** Fields from a newer writer that this version does not know, kept so the event encodes back unchanged. */
        val unknownExtensions: List<WireExtension> = emptyList(),
    ) : RoomEventPayload {
        val kind: RoomEventKind = RoomEventKind.MEMBER_JOIN

        override fun encode(): ByteArray {
            val writer = ByteWriter(16)
            writer.writeByte(kind.wireValue)
            WireExtensions.writeTrailing(writer, emptyList(), unknownExtensions)
            return writer.toByteArray()
        }

        companion object {
            fun decode(bytes: ByteArray): MemberJoin {
                val reader = ByteReader(bytes)
                requireKind(reader, RoomEventKind.MEMBER_JOIN)
                val extensions = WireExtensions.readTrailing(reader)
                reader.requireFullyRead()
                return MemberJoin(extensions)
            }
        }
    }

    /**
     * Bans [targetAccountId]: the target is removed and cannot rejoin until unbanned. Admin-gated; the owner is irrevocable.
     */
    data class MemberBan(
        val targetAccountId: AccountId,
        /** The control node this event executes or answers, or null; the reconciler's stale-view check reads it. */
        val cause: MessageId? = null,
        /** Fields from a newer writer that this version does not know, kept so the event encodes back unchanged. */
        val unknownExtensions: List<WireExtension> = emptyList(),
    ) : RoomEventPayload {
        val kind: RoomEventKind = RoomEventKind.MEMBER_BAN

        init {
            require(unknownExtensions.none { it.tag == TAG_CAUSE }) { "unknown extension uses a known tag" }
        }

        override fun encode(): ByteArray {
            val writer = ByteWriter(64)
            writer.writeByte(kind.wireValue)
            writer.writeString(targetAccountId.id)
            WireExtensions.writeTrailing(writer, causeExtensions(cause), unknownExtensions)
            return writer.toByteArray()
        }

        companion object {
            fun decode(bytes: ByteArray): MemberBan {
                val reader = ByteReader(bytes)
                requireKind(reader, RoomEventKind.MEMBER_BAN)
                val targetAccountId = AccountId(reader.readString())
                val extensions = WireExtensions.readTrailing(reader)
                reader.requireFullyRead()
                return MemberBan(targetAccountId, readCause(extensions), withoutCause(extensions))
            }
        }
    }

    /**
     * Lifts the ban on [targetAccountId]. Admin-gated; the target is not re-added.
     */
    data class MemberUnban(
        val targetAccountId: AccountId,
        /** The control node this event executes or answers, or null; the reconciler's stale-view check reads it. */
        val cause: MessageId? = null,
        /** Fields from a newer writer that this version does not know, kept so the event encodes back unchanged. */
        val unknownExtensions: List<WireExtension> = emptyList(),
    ) : RoomEventPayload {
        val kind: RoomEventKind = RoomEventKind.MEMBER_UNBAN

        init {
            require(unknownExtensions.none { it.tag == TAG_CAUSE }) { "unknown extension uses a known tag" }
        }

        override fun encode(): ByteArray {
            val writer = ByteWriter(64)
            writer.writeByte(kind.wireValue)
            writer.writeString(targetAccountId.id)
            WireExtensions.writeTrailing(writer, causeExtensions(cause), unknownExtensions)
            return writer.toByteArray()
        }

        companion object {
            fun decode(bytes: ByteArray): MemberUnban {
                val reader = ByteReader(bytes)
                requireKind(reader, RoomEventKind.MEMBER_UNBAN)
                val targetAccountId = AccountId(reader.readString())
                val extensions = WireExtensions.readTrailing(reader)
                reader.requireFullyRead()
                return MemberUnban(targetAccountId, readCause(extensions), withoutCause(extensions))
            }
        }
    }

    /**
     * Sets the bits [target] holds beyond the room's default ([extraBits]); an empty set clears the grant.
     * Admin-gated. Unknown bits are kept for re-encoding and have no effect.
     */
    data class SetAccess(
        val target: AccountId,
        val extraBits: AccessBits,
        /** The control node this event executes or answers, or null; the reconciler's stale-view check reads it. */
        val cause: MessageId? = null,
        /** Fields from a newer writer that this version does not know, kept so the event encodes back unchanged. */
        val unknownExtensions: List<WireExtension> = emptyList(),
    ) : RoomEventPayload {
        val kind: RoomEventKind = RoomEventKind.SET_ACCESS

        init {
            require(unknownExtensions.none { it.tag == TAG_CAUSE }) { "unknown extension uses a known tag" }
        }

        override fun encode(): ByteArray {
            val writer = ByteWriter(64)
            writer.writeByte(kind.wireValue)
            writer.writeString(target.id)
            extraBits.encode(writer)
            WireExtensions.writeTrailing(writer, causeExtensions(cause), unknownExtensions)
            return writer.toByteArray()
        }

        companion object {
            fun decode(bytes: ByteArray): SetAccess {
                val reader = ByteReader(bytes)
                requireKind(reader, RoomEventKind.SET_ACCESS)
                val target = AccountId(reader.readString())
                val extraBits = AccessBits.decode(reader)
                val extensions = WireExtensions.readTrailing(reader)
                reader.requireFullyRead()
                return SetAccess(target, extraBits, readCause(extensions), withoutCause(extensions))
            }
        }
    }

    /**
     * Sets the room setting [key] to [value]; a null value removes it. Admin-gated. The fold ignores keys
     * it does not register (see [SettingKeys]) and values that do not parse.
     */
    data class SettingSet(
        val key: String,
        val value: String?,
        /** The control node this event executes or answers, or null; the reconciler's stale-view check reads it. */
        val cause: MessageId? = null,
        /** Fields from a newer writer that this version does not know, kept so the event encodes back unchanged. */
        val unknownExtensions: List<WireExtension> = emptyList(),
    ) : RoomEventPayload {
        val kind: RoomEventKind = RoomEventKind.SETTING_SET

        init {
            require(unknownExtensions.none { it.tag == TAG_CAUSE }) { "unknown extension uses a known tag" }
        }

        override fun encode(): ByteArray {
            val writer = ByteWriter(64)
            writer.writeByte(kind.wireValue)
            writer.writeString(key)
            writer.writeNullableString(value)
            WireExtensions.writeTrailing(writer, causeExtensions(cause), unknownExtensions)
            return writer.toByteArray()
        }

        companion object {
            fun decode(bytes: ByteArray): SettingSet {
                val reader = ByteReader(bytes)
                requireKind(reader, RoomEventKind.SETTING_SET)
                val key = reader.readBoundedString(MetadataBounds.MAX_KEY_BYTES)
                val value = reader.readBoundedNullableString(SettingKeys.MAX_VALUE_BYTES)
                val extensions = WireExtensions.readTrailing(reader)
                reader.requireFullyRead()
                return SettingSet(key, value, readCause(extensions), withoutCause(extensions))
            }
        }
    }

    /**
     * A diff of the space's metadata: each entry in [entries] and [media] sets its key, a null value or
     * null ref deletes it. Admin-gated, in the control room only.
     */
    data class SpaceMetadataSet(
        val entries: List<MetadataEntry>,
        val media: List<MediaEntry>,
        /** Fields from a newer writer that this version does not know, kept so the event encodes back unchanged. */
        val unknownExtensions: List<WireExtension> = emptyList(),
    ) : RoomEventPayload {
        val kind: RoomEventKind = RoomEventKind.SPACE_METADATA_SET

        override fun encode(): ByteArray {
            val writer = ByteWriter(128)
            writer.writeByte(kind.wireValue)
            writeEntries(writer, entries)
            writeMedia(writer, media)
            WireExtensions.writeTrailing(writer, emptyList(), unknownExtensions)
            return writer.toByteArray()
        }

        companion object {
            fun decode(bytes: ByteArray): SpaceMetadataSet {
                val reader = ByteReader(bytes)
                requireKind(reader, RoomEventKind.SPACE_METADATA_SET)
                val entries = readEntries(reader)
                val media = readMedia(reader)
                val extensions = WireExtensions.readTrailing(reader)
                reader.requireFullyRead()
                return SpaceMetadataSet(entries, media, extensions)
            }
        }
    }

    /**
     * Links [roomId] of [roomType] into the space. Admin-gated, in the control room only. A room type this
     * version does not know decodes as `UNSUPPORTED`.
     */
    data class SpaceRoomLink(
        val roomId: RoomId,
        val roomType: RoomType,
        /** Fields from a newer writer that this version does not know, kept so the event encodes back unchanged. */
        val unknownExtensions: List<WireExtension> = emptyList(),
    ) : RoomEventPayload {
        val kind: RoomEventKind = RoomEventKind.SPACE_ROOM_LINK

        override fun encode(): ByteArray {
            val writer = ByteWriter(64)
            writer.writeByte(kind.wireValue)
            require(roomType != RoomType.UNSUPPORTED) { "room type UNSUPPORTED is local-only and never written" }
            writer.writeUuid(roomId.value)
            writer.writeByte(roomType.wireValue)
            WireExtensions.writeTrailing(writer, emptyList(), unknownExtensions)
            return writer.toByteArray()
        }

        companion object {
            fun decode(bytes: ByteArray): SpaceRoomLink {
                val reader = ByteReader(bytes)
                requireKind(reader, RoomEventKind.SPACE_ROOM_LINK)
                val roomId = RoomId(reader.readUuid())
                val roomType = RoomType.fromWireValue(reader.readByte())
                val extensions = WireExtensions.readTrailing(reader)
                reader.requireFullyRead()
                return SpaceRoomLink(roomId, roomType, extensions)
            }
        }
    }

    /**
     * Sets the bits [roleId] holds in the linked room [roomId] to [bits]. Admin-gated, in the control room only.
     */
    data class SpaceRoomAccessSet(
        val roomId: RoomId,
        val roleId: RoleId,
        val bits: AccessBits,
        /** Fields from a newer writer that this version does not know, kept so the event encodes back unchanged. */
        val unknownExtensions: List<WireExtension> = emptyList(),
    ) : RoomEventPayload {
        val kind: RoomEventKind = RoomEventKind.SPACE_ROOM_ACCESS_SET

        override fun encode(): ByteArray {
            val writer = ByteWriter(64)
            writer.writeByte(kind.wireValue)
            writer.writeUuid(roomId.value)
            writer.writeUuid(roleId.value)
            bits.encode(writer)
            WireExtensions.writeTrailing(writer, emptyList(), unknownExtensions)
            return writer.toByteArray()
        }

        companion object {
            fun decode(bytes: ByteArray): SpaceRoomAccessSet {
                val reader = ByteReader(bytes)
                requireKind(reader, RoomEventKind.SPACE_ROOM_ACCESS_SET)
                val roomId = RoomId(reader.readUuid())
                val roleId = RoleId(reader.readUuid())
                val bits = AccessBits.decode(reader)
                val extensions = WireExtensions.readTrailing(reader)
                reader.requireFullyRead()
                return SpaceRoomAccessSet(roomId, roleId, bits, extensions)
            }
        }
    }

    /**
     * Sets the setting [key] of the linked room [roomId] to [value]; a null value removes it. Admin-gated,
     * in the control room only.
     */
    data class SpaceRoomSettingSet(
        val roomId: RoomId,
        val key: String,
        val value: String?,
        /** Fields from a newer writer that this version does not know, kept so the event encodes back unchanged. */
        val unknownExtensions: List<WireExtension> = emptyList(),
    ) : RoomEventPayload {
        val kind: RoomEventKind = RoomEventKind.SPACE_ROOM_SETTING_SET

        override fun encode(): ByteArray {
            val writer = ByteWriter(64)
            writer.writeByte(kind.wireValue)
            writer.writeUuid(roomId.value)
            writer.writeString(key)
            writer.writeNullableString(value)
            WireExtensions.writeTrailing(writer, emptyList(), unknownExtensions)
            return writer.toByteArray()
        }

        companion object {
            fun decode(bytes: ByteArray): SpaceRoomSettingSet {
                val reader = ByteReader(bytes)
                requireKind(reader, RoomEventKind.SPACE_ROOM_SETTING_SET)
                val roomId = RoomId(reader.readUuid())
                val key = reader.readBoundedString(MetadataBounds.MAX_KEY_BYTES)
                val value = reader.readBoundedNullableString(SettingKeys.MAX_VALUE_BYTES)
                val extensions = WireExtensions.readTrailing(reader)
                reader.requireFullyRead()
                return SpaceRoomSettingSet(roomId, key, value, extensions)
            }
        }
    }

    /**
     * A diff of the linked room [roomId]'s metadata, like [SpaceMetadataSet]. Admin-gated, in the control
     * room only.
     */
    data class SpaceRoomMetadataSet(
        val roomId: RoomId,
        val entries: List<MetadataEntry>,
        val media: List<MediaEntry>,
        /** Fields from a newer writer that this version does not know, kept so the event encodes back unchanged. */
        val unknownExtensions: List<WireExtension> = emptyList(),
    ) : RoomEventPayload {
        val kind: RoomEventKind = RoomEventKind.SPACE_ROOM_METADATA_SET

        override fun encode(): ByteArray {
            val writer = ByteWriter(128)
            writer.writeByte(kind.wireValue)
            writer.writeUuid(roomId.value)
            writeEntries(writer, entries)
            writeMedia(writer, media)
            WireExtensions.writeTrailing(writer, emptyList(), unknownExtensions)
            return writer.toByteArray()
        }

        companion object {
            fun decode(bytes: ByteArray): SpaceRoomMetadataSet {
                val reader = ByteReader(bytes)
                requireKind(reader, RoomEventKind.SPACE_ROOM_METADATA_SET)
                val roomId = RoomId(reader.readUuid())
                val entries = readEntries(reader)
                val media = readMedia(reader)
                val extensions = WireExtensions.readTrailing(reader)
                reader.requireFullyRead()
                return SpaceRoomMetadataSet(roomId, entries, media, extensions)
            }
        }
    }

    /**
     * Creates the custom role [roleId] with [entries] as its initial metadata. Admin-gated, in the control
     * room only. The id is random and never reused.
     */
    data class RoleCreated(
        val roleId: RoleId,
        val entries: List<MetadataEntry>,
        /** Fields from a newer writer that this version does not know, kept so the event encodes back unchanged. */
        val unknownExtensions: List<WireExtension> = emptyList(),
    ) : RoomEventPayload {
        val kind: RoomEventKind = RoomEventKind.ROLE_CREATED

        override fun encode(): ByteArray {
            val writer = ByteWriter(128)
            writer.writeByte(kind.wireValue)
            writer.writeUuid(roleId.value)
            writeEntries(writer, entries)
            WireExtensions.writeTrailing(writer, emptyList(), unknownExtensions)
            return writer.toByteArray()
        }

        companion object {
            fun decode(bytes: ByteArray): RoleCreated {
                val reader = ByteReader(bytes)
                requireKind(reader, RoomEventKind.ROLE_CREATED)
                val roleId = RoleId(reader.readUuid())
                val entries = readEntries(reader)
                val extensions = WireExtensions.readTrailing(reader)
                reader.requireFullyRead()
                return RoleCreated(roleId, entries, extensions)
            }
        }
    }

    /**
     * A diff of the metadata of the role [roleId] (a live custom role or the default role): each entry in
     * [entries] sets its key, a null value deletes it. Text only, no media. Admin-gated, in the control
     * room only.
     */
    data class RoleMetadataSet(
        val roleId: RoleId,
        val entries: List<MetadataEntry>,
        /** Fields from a newer writer that this version does not know, kept so the event encodes back unchanged. */
        val unknownExtensions: List<WireExtension> = emptyList(),
    ) : RoomEventPayload {
        val kind: RoomEventKind = RoomEventKind.ROLE_METADATA_SET

        override fun encode(): ByteArray {
            val writer = ByteWriter(128)
            writer.writeByte(kind.wireValue)
            writer.writeUuid(roleId.value)
            writeEntries(writer, entries)
            WireExtensions.writeTrailing(writer, emptyList(), unknownExtensions)
            return writer.toByteArray()
        }

        companion object {
            fun decode(bytes: ByteArray): RoleMetadataSet {
                val reader = ByteReader(bytes)
                requireKind(reader, RoomEventKind.ROLE_METADATA_SET)
                val roleId = RoleId(reader.readUuid())
                val entries = readEntries(reader)
                val extensions = WireExtensions.readTrailing(reader)
                reader.requireFullyRead()
                return RoleMetadataSet(roleId, entries, extensions)
            }
        }
    }

    /**
     * Assigns the live custom role [roleId] to [account], an `ACTIVE` member of the control room. Admin-gated,
     * in the control room only. An unassign concurrent with it wins.
     */
    data class RoleAssign(
        val account: AccountId,
        val roleId: RoleId,
        /** Fields from a newer writer that this version does not know, kept so the event encodes back unchanged. */
        val unknownExtensions: List<WireExtension> = emptyList(),
    ) : RoomEventPayload {
        val kind: RoomEventKind = RoomEventKind.ROLE_ASSIGN

        override fun encode(): ByteArray {
            val writer = ByteWriter(64)
            writer.writeByte(kind.wireValue)
            writer.writeString(account.id)
            writer.writeUuid(roleId.value)
            WireExtensions.writeTrailing(writer, emptyList(), unknownExtensions)
            return writer.toByteArray()
        }

        companion object {
            fun decode(bytes: ByteArray): RoleAssign {
                val reader = ByteReader(bytes)
                requireKind(reader, RoomEventKind.ROLE_ASSIGN)
                val account = AccountId(reader.readString())
                val roleId = RoleId(reader.readUuid())
                val extensions = WireExtensions.readTrailing(reader)
                reader.requireFullyRead()
                return RoleAssign(account, roleId, extensions)
            }
        }
    }

    /**
     * Withdraws the custom role [roleId] from [account]. Admin-gated, in the control room only. It wins over
     * a concurrent [RoleAssign] of the same pair.
     */
    data class RoleUnassign(
        val account: AccountId,
        val roleId: RoleId,
        /** Fields from a newer writer that this version does not know, kept so the event encodes back unchanged. */
        val unknownExtensions: List<WireExtension> = emptyList(),
    ) : RoomEventPayload {
        val kind: RoomEventKind = RoomEventKind.ROLE_UNASSIGN

        override fun encode(): ByteArray {
            val writer = ByteWriter(64)
            writer.writeByte(kind.wireValue)
            writer.writeString(account.id)
            writer.writeUuid(roleId.value)
            WireExtensions.writeTrailing(writer, emptyList(), unknownExtensions)
            return writer.toByteArray()
        }

        companion object {
            fun decode(bytes: ByteArray): RoleUnassign {
                val reader = ByteReader(bytes)
                requireKind(reader, RoomEventKind.ROLE_UNASSIGN)
                val account = AccountId(reader.readString())
                val roleId = RoleId(reader.readUuid())
                val extensions = WireExtensions.readTrailing(reader)
                reader.requireFullyRead()
                return RoleUnassign(account, roleId, extensions)
            }
        }
    }

    /**
     * Deletes the custom role [roleId] for good: its assignments, access-map entries and metadata go, and
     * any later event naming it is ignored. Admin-gated, in the control room only.
     */
    data class RoleDeleted(
        val roleId: RoleId,
        /** Fields from a newer writer that this version does not know, kept so the event encodes back unchanged. */
        val unknownExtensions: List<WireExtension> = emptyList(),
    ) : RoomEventPayload {
        val kind: RoomEventKind = RoomEventKind.ROLE_DELETED

        override fun encode(): ByteArray {
            val writer = ByteWriter(32)
            writer.writeByte(kind.wireValue)
            writer.writeUuid(roleId.value)
            WireExtensions.writeTrailing(writer, emptyList(), unknownExtensions)
            return writer.toByteArray()
        }

        companion object {
            fun decode(bytes: ByteArray): RoleDeleted {
                val reader = ByteReader(bytes)
                requireKind(reader, RoomEventKind.ROLE_DELETED)
                val roleId = RoleId(reader.readUuid())
                val extensions = WireExtensions.readTrailing(reader)
                reader.requireFullyRead()
                return RoleDeleted(roleId, extensions)
            }
        }
    }

    /**
     * Sets what the author wants of its relation with the other account of a `DIRECT` room
     * (docs/modules/friends/friends.md §4.1); what it does depends on the pair's state at its position, decided by the room
     * fold. Ignored in every other room type. A [value] byte this version does not know decodes to
     * [RelationValue.UNSUPPORTED], and the node is judged `UNSUPPORTED` until an upgrade.
     */
    data class RelationSet(
        val value: RelationValue,
        /** Fields from a newer writer that this version does not know, kept so the event encodes back unchanged. */
        val unknownExtensions: List<WireExtension> = emptyList(),
    ) : RoomEventPayload {
        val kind: RoomEventKind = RoomEventKind.RELATION_SET

        override fun encode(): ByteArray {
            require(value != RelationValue.UNSUPPORTED) { "relation value UNSUPPORTED is local-only and never written" }
            val writer = ByteWriter(16)
            writer.writeByte(kind.wireValue)
            writer.writeByte(value.wireValue)
            WireExtensions.writeTrailing(writer, emptyList(), unknownExtensions)
            return writer.toByteArray()
        }

        companion object {
            fun decode(bytes: ByteArray): RelationSet {
                val reader = ByteReader(bytes)
                requireKind(reader, RoomEventKind.RELATION_SET)
                val value = RelationValue.fromWireValue(reader.readByte())
                val extensions = WireExtensions.readTrailing(reader)
                reader.requireFullyRead()
                return RelationSet(value, extensions)
            }
        }
    }

    /**
     * The genesis of its author's self room (docs/greenfield/self-room.md §2). The room id says whose room it is, so it
     * carries nothing. An event of its own rather than a [RoomCreated], which an older version would reject for good.
     */
    data class SelfRoomCreated(
        /** Fields from a newer writer that this version does not know, kept so the event encodes back unchanged. */
        val unknownExtensions: List<WireExtension> = emptyList(),
    ) : RoomEventPayload {
        val kind: RoomEventKind = RoomEventKind.SELF_ROOM_CREATED

        override fun encode(): ByteArray {
            val writer = ByteWriter(8)
            writer.writeByte(kind.wireValue)
            WireExtensions.writeTrailing(writer, emptyList(), unknownExtensions)
            return writer.toByteArray()
        }

        companion object {
            fun decode(bytes: ByteArray): SelfRoomCreated {
                val reader = ByteReader(bytes)
                requireKind(reader, RoomEventKind.SELF_ROOM_CREATED)
                val extensions = WireExtensions.readTrailing(reader)
                reader.requireFullyRead()
                return SelfRoomCreated(extensions)
            }
        }
    }

    /**
     * Sets private settings of the author's account (docs/greenfield/self-room.md §3). Only the fold of its self room
     * reads it: the last write of a setting wins. An [initial] event takes over what a device had set on its own before,
     * so each of its settings counts only where nothing set it before.
     */
    data class AccountSettingsSet(
        val settings: List<AccountSetting>,
        val initial: Boolean = false,
        /** Fields from a newer writer that this version does not know, kept so the event encodes back unchanged. */
        val unknownExtensions: List<WireExtension> = emptyList(),
    ) : RoomEventPayload {
        val kind: RoomEventKind = RoomEventKind.ACCOUNT_SETTINGS_SET

        init {
            require(settings.size in 1..MAX_SETTINGS) { "an event sets 1 to $MAX_SETTINGS settings" }
        }

        override fun encode(): ByteArray {
            val writer = ByteWriter(64)
            writer.writeByte(kind.wireValue)
            writer.writeByte(if (initial) 1 else 0)
            writer.writeInt(settings.size)
            settings.forEach { it.write(writer) }
            WireExtensions.writeTrailing(writer, emptyList(), unknownExtensions)
            return writer.toByteArray()
        }

        companion object {
            /** Settings in one event; a device that sets more writes several. */
            const val MAX_SETTINGS: Int = 256

            fun decode(bytes: ByteArray): AccountSettingsSet {
                val reader = ByteReader(bytes)
                requireKind(reader, RoomEventKind.ACCOUNT_SETTINGS_SET)
                val initial = reader.readFlag()
                val settings = List(reader.readCount(MAX_SETTINGS, AccountSetting.MIN_BYTES)) { AccountSetting.read(reader) }
                val extensions = WireExtensions.readTrailing(reader)
                reader.requireFullyRead()
                return AccountSettingsSet(settings, initial, extensions)
            }
        }
    }

    /**
     * An event of a kind this version does not know, produced only by [decode]; this device never
     * builds one. Its node is never folded: it gets the `UNSUPPORTED` verdict, and is judged again
     * after an upgrade. The bytes are kept so the event encodes back unchanged.
     */
    class Unknown(val kindWire: Byte, bytes: ByteArray) : RoomEventPayload {
        private val bytes: ByteArray = bytes.copyOf()

        override fun encode(): ByteArray = bytes.copyOf()

        override fun equals(other: Any?): Boolean =
            other is Unknown && kindWire == other.kindWire && bytes.contentEquals(other.bytes)

        override fun hashCode(): Int = 31 * kindWire + bytes.contentHashCode()

        override fun toString(): String = "Unknown(kindWire=$kindWire, ${bytes.size} bytes)"
    }

    companion object {
        fun decode(bytes: ByteArray): RoomEventPayload {
            val first = ByteReader(bytes).readByte()
            val kind = RoomEventKind.fromWireValue(first) ?: return Unknown(first, bytes)
            return when (kind) {
                RoomEventKind.ROOM_CREATED -> RoomCreated.decode(bytes)
                RoomEventKind.MEMBER_ADD -> MemberAdd.decode(bytes)
                RoomEventKind.MEMBER_REMOVE -> MemberRemove.decode(bytes)
                RoomEventKind.ADD_ADMIN -> AddAdmin.decode(bytes)
                RoomEventKind.REMOVE_ADMIN -> RemoveAdmin.decode(bytes)
                RoomEventKind.MEMBER_INVITE -> MemberInvite.decode(bytes)
                RoomEventKind.MEMBER_JOIN -> MemberJoin.decode(bytes)
                RoomEventKind.MEMBER_BAN -> MemberBan.decode(bytes)
                RoomEventKind.MEMBER_UNBAN -> MemberUnban.decode(bytes)
                RoomEventKind.SET_ACCESS -> SetAccess.decode(bytes)
                RoomEventKind.SETTING_SET -> SettingSet.decode(bytes)
                RoomEventKind.SPACE_METADATA_SET -> SpaceMetadataSet.decode(bytes)
                RoomEventKind.SPACE_ROOM_LINK -> SpaceRoomLink.decode(bytes)
                RoomEventKind.SPACE_ROOM_ACCESS_SET -> SpaceRoomAccessSet.decode(bytes)
                RoomEventKind.SPACE_ROOM_SETTING_SET -> SpaceRoomSettingSet.decode(bytes)
                RoomEventKind.SPACE_ROOM_METADATA_SET -> SpaceRoomMetadataSet.decode(bytes)
                RoomEventKind.ROLE_CREATED -> RoleCreated.decode(bytes)
                RoomEventKind.ROLE_METADATA_SET -> RoleMetadataSet.decode(bytes)
                RoomEventKind.ROLE_ASSIGN -> RoleAssign.decode(bytes)
                RoomEventKind.ROLE_UNASSIGN -> RoleUnassign.decode(bytes)
                RoomEventKind.ROLE_DELETED -> RoleDeleted.decode(bytes)
                RoomEventKind.RELATION_SET -> RelationSet.decode(bytes)
                RoomEventKind.SELF_ROOM_CREATED -> SelfRoomCreated.decode(bytes)
                RoomEventKind.ACCOUNT_SETTINGS_SET -> AccountSettingsSet.decode(bytes)
            }
        }
    }
}

internal enum class RoomEventKind(val wireValue: Byte) {
    ROOM_CREATED(1),
    MEMBER_ADD(2),
    MEMBER_REMOVE(3),
    ADD_ADMIN(4),
    REMOVE_ADMIN(5),
    MEMBER_INVITE(6),
    MEMBER_JOIN(7),
    MEMBER_BAN(8),
    MEMBER_UNBAN(9),
    SET_ACCESS(10),
    SETTING_SET(11),
    SPACE_METADATA_SET(12),
    SPACE_ROOM_LINK(13),
    SPACE_ROOM_ACCESS_SET(14),
    SPACE_ROOM_SETTING_SET(15),
    SPACE_ROOM_METADATA_SET(16),
    ROLE_CREATED(17),
    ROLE_METADATA_SET(18),
    ROLE_ASSIGN(19),
    ROLE_UNASSIGN(20),
    ROLE_DELETED(21),
    RELATION_SET(22),
    SELF_ROOM_CREATED(23),
    ACCOUNT_SETTINGS_SET(24);

    companion object {
        /** The kind written as [value], or null for a kind this version does not know. */
        fun fromWireValue(value: Byte): RoomEventKind? = entries.firstOrNull { it.wireValue == value }
    }
}

/** The value of a [RoomEventPayload.RelationSet]: what its author wants of the pair's relation. */
internal enum class RelationValue(val wireValue: Byte) {
    /** Withdraw a request, remove a friend, or lift the author's block. */
    NONE(0),

    /** Request friendship, or accept the other's request. */
    FRIEND(1),

    /** Decline the other's request. */
    DECLINED(2),

    /** Block the other account (silently, docs/modules/friends/friends.md §4.6). */
    BLOCKED(3),

    /** Local-only: a value this version does not know. Never written; its node is judged `UNSUPPORTED`. */
    UNSUPPORTED(-1);

    companion object {
        /** The value written as [value]; one this version does not know is [UNSUPPORTED], never a failure. */
        fun fromWireValue(value: Byte): RelationValue =
            entries.firstOrNull { it.wireValue >= 0 && it.wireValue == value } ?: UNSUPPORTED
    }
}

/** One setting of a room: [value] is null only in a [RoomEventPayload.SettingSet] that removes [key]. */
internal data class SettingEntry(val key: String, val value: String?)

/** The setting keys the fold registers, with their registered values. The codec carries any key. */
internal object SettingKeys {
    /** The most bytes a setting value may carry on the wire: the longest registered one, [DEFAULT_BITS] as hex of [MAX_ACCESS_BIT_BYTES] bytes. */
    const val MAX_VALUE_BYTES: Int = 2 * MAX_ACCESS_BIT_BYTES

    /** The default access bits of a room: the bytes of an `AccessBits` in lowercase hex ([AccessBits.toHex]). */
    const val DEFAULT_BITS: String = "defaultBits"

    /** Whether a space is joined without an invitation: [JOIN_POLICY_OPEN] or [JOIN_POLICY_CLOSED]. */
    const val JOIN_POLICY: String = "joinPolicy"
    const val JOIN_POLICY_OPEN: String = "open"
    const val JOIN_POLICY_CLOSED: String = "closed"

    /** [ARCHIVED_TRUE] when archived; absent otherwise. */
    const val ARCHIVED: String = "archived"
    const val ARCHIVED_TRUE: String = "true"
}

/** Extension tag shared by every kind with a `cause`: the 16 bytes of the cited [MessageId]. */
private const val TAG_CAUSE: Int = 1
private const val MESSAGE_ID_BYTES = 16

/** Smallest encoded setting: an empty key (u16 length) and a null value (u16 marker). */
private const val MIN_SETTING_BYTES = 2 + 2

private fun requireKind(reader: ByteReader, kind: RoomEventKind) {
    require(reader.readByte() == kind.wireValue) { "Expected ${kind.name} event kind" }
}

private fun causeExtensions(cause: MessageId?): List<WireExtension> =
    listOfNotNull(cause?.let { WireExtension(TAG_CAUSE, it.value.toByteArray()) })

private fun readCause(extensions: List<WireExtension>): MessageId? =
    extensions.firstOrNull { it.tag == TAG_CAUSE }?.let {
        require(it.value.size == MESSAGE_ID_BYTES) { "cause must hold a message id" }
        MessageId(Uuid.fromByteArray(it.value))
    }

private fun withoutCause(extensions: List<WireExtension>): List<WireExtension> =
    extensions.filter { it.tag != TAG_CAUSE }

private fun writeSettings(writer: ByteWriter, settings: List<SettingEntry>) {
    require(settings.size <= WireExtension.MAX_U16) { "too many settings" }
    writer.writeShort(settings.size)
    settings.forEach {
        writer.writeString(it.key)
        writer.writeNullableString(it.value)
    }
}

/** Reads a u16-counted settings list; the count is checked against the bytes left, each key against the key bound. */
private fun readSettings(reader: ByteReader): List<SettingEntry> {
    val count = reader.readShort()
    require(count <= reader.remaining / MIN_SETTING_BYTES) { "setting count $count exceeds the remaining bytes" }
    return List(count) {
        SettingEntry(reader.readBoundedString(MetadataBounds.MAX_KEY_BYTES), reader.readNullableString())
    }
}
