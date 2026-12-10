package org.yapyap.protocol.envelopes

import org.yapyap.protocol.AccountId
import org.yapyap.protocol.ByteReader
import org.yapyap.protocol.ByteWriter
import org.yapyap.protocol.DagPayloadType
import org.yapyap.protocol.MAX_ROOM_CREATED_MEMBERS
import org.yapyap.protocol.RoomType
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
     * Genesis content of a chat room. Only a node with `prevIds == []` may carry this;
     * only a node whose `roomId` matches the genesis derivation may land it (both
     * enforced at ingest, not here). The genesis author becomes owner by definition.
     * An empty [roomName] means the room is unnamed (the GUI renders participant
     * names instead); it travels verbatim and is never invented by the backend.
     *
     * Member-list targets are ungated in the fold; rows for still-unknown accounts
     * are deferred at projection time.
     *
     * The optional [spaceId] names the space this room belongs to (creator-declared,
     * immutable: a room never moves between spaces). The fold never validates or
     * consumes it — like member-list targets, an unknown space is ungated in the
     * fold and resolved at projection time. Null until spaces exist.
     */
    data class RoomCreated(
        val initialMemberIds: List<AccountId>,
        val roomName: String,
        val roomType: RoomType,
        val spaceId: Uuid?,
        /** Fields from a newer writer that this version does not know, kept so the event encodes back unchanged. */
        val unknownExtensions: List<WireExtension> = emptyList(),
    ) : RoomEventPayload {
        val kind: RoomEventKind = RoomEventKind.ROOM_CREATED

        init {
            require(roomType != RoomType.GLOBAL_CONTROL) { "chat rooms must not use GLOBAL_CONTROL" }
            require(roomType != RoomType.UNKNOWN) { "room type UNKNOWN is local-only" }
            require(initialMemberIds.size <= MAX_ROOM_CREATED_MEMBERS) {
                "a room starts with at most $MAX_ROOM_CREATED_MEMBERS members"
            }
        }

        override fun encode(): ByteArray {
            require(roomType != RoomType.UNSUPPORTED) { "room type UNSUPPORTED is local-only and never written" }
            val writer = ByteWriter(64 + roomName.length + initialMemberIds.size * 40)
            writer.writeByte(kind.wireValue)
            writer.writeInt(initialMemberIds.size)
            initialMemberIds.forEach { writer.writeString(it.id) }
            writer.writeString(roomName)
            writer.writeByte(roomType.wireValue)
            writer.writeNullableUuid(spaceId)
            WireExtensions.writeTrailing(writer, emptyList(), unknownExtensions)
            return writer.toByteArray()
        }

        companion object {
            fun decode(bytes: ByteArray): RoomCreated {
                val reader = ByteReader(bytes)
                require(reader.readByte() == RoomEventKind.ROOM_CREATED.wireValue) {
                    "Expected ROOM_CREATED event kind"
                }
                val members = List(reader.readCount(MAX_ROOM_CREATED_MEMBERS, 2)) { AccountId(reader.readString()) }
                val roomName = reader.readString()
                val roomType = RoomType.fromWireValue(reader.readByte())
                val spaceId = reader.readNullableUuid()
                val unknownExtensions = WireExtensions.readTrailing(reader)
                reader.requireFullyRead()
                return RoomCreated(members, roomName, roomType, spaceId, unknownExtensions)
            }
        }
    }

    /** Adds [targetAccountId] as `MEMBER`. Admin-gated at fold position (seal-subject). */
    data class MemberAdd(
        val targetAccountId: AccountId,
        /** Fields from a newer writer that this version does not know, kept so the event encodes back unchanged. */
        val unknownExtensions: List<WireExtension> = emptyList(),
    ) : RoomEventPayload {
        val kind: RoomEventKind = RoomEventKind.MEMBER_ADD

        override fun encode(): ByteArray {
            val writer = ByteWriter(64)
            writer.writeByte(kind.wireValue)
            writer.writeString(targetAccountId.id)
            WireExtensions.writeTrailing(writer, emptyList(), unknownExtensions)
            return writer.toByteArray()
        }

        companion object {
            fun decode(bytes: ByteArray): MemberAdd {
                val reader = ByteReader(bytes)
                require(reader.readByte() == RoomEventKind.MEMBER_ADD.wireValue) {
                    "Expected MEMBER_ADD event kind"
                }
                val targetAccountId = AccountId(reader.readString())
                val unknownExtensions = WireExtensions.readTrailing(reader)
                reader.requireFullyRead()
                return MemberAdd(targetAccountId, unknownExtensions)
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
        /** Fields from a newer writer that this version does not know, kept so the event encodes back unchanged. */
        val unknownExtensions: List<WireExtension> = emptyList(),
    ) : RoomEventPayload {
        val kind: RoomEventKind = RoomEventKind.MEMBER_REMOVE

        override fun encode(): ByteArray {
            val writer = ByteWriter(96)
            writer.writeByte(kind.wireValue)
            writer.writeString(targetAccountId.id)
            writer.writeNullableString(successorAccountId?.id)
            WireExtensions.writeTrailing(writer, emptyList(), unknownExtensions)
            return writer.toByteArray()
        }

        companion object {
            fun decode(bytes: ByteArray): MemberRemove {
                val reader = ByteReader(bytes)
                require(reader.readByte() == RoomEventKind.MEMBER_REMOVE.wireValue) {
                    "Expected MEMBER_REMOVE event kind"
                }
                val targetAccountId = AccountId(reader.readString())
                val successorAccountId = reader.readNullableString()?.let(::AccountId)
                val unknownExtensions = WireExtensions.readTrailing(reader)
                reader.requireFullyRead()
                return MemberRemove(targetAccountId, successorAccountId, unknownExtensions)
            }
        }
    }

    /** Grants admin to [targetAccountId]. Admin-gated at fold position (seal-subject). */
    data class AddAdmin(
        val targetAccountId: AccountId,
        /** Fields from a newer writer that this version does not know, kept so the event encodes back unchanged. */
        val unknownExtensions: List<WireExtension> = emptyList(),
    ) : RoomEventPayload {
        val kind: RoomEventKind = RoomEventKind.ADD_ADMIN

        override fun encode(): ByteArray {
            val writer = ByteWriter(64)
            writer.writeByte(kind.wireValue)
            writer.writeString(targetAccountId.id)
            WireExtensions.writeTrailing(writer, emptyList(), unknownExtensions)
            return writer.toByteArray()
        }

        companion object {
            fun decode(bytes: ByteArray): AddAdmin {
                val reader = ByteReader(bytes)
                require(reader.readByte() == RoomEventKind.ADD_ADMIN.wireValue) {
                    "Expected ADD_ADMIN event kind"
                }
                val targetAccountId = AccountId(reader.readString())
                val unknownExtensions = WireExtensions.readTrailing(reader)
                reader.requireFullyRead()
                return AddAdmin(targetAccountId, unknownExtensions)
            }
        }
    }

    /** Revokes admin from [targetAccountId]; same authorization as [AddAdmin]; owner irrevocable. */
    data class RemoveAdmin(
        val targetAccountId: AccountId,
        /** Fields from a newer writer that this version does not know, kept so the event encodes back unchanged. */
        val unknownExtensions: List<WireExtension> = emptyList(),
    ) : RoomEventPayload {
        val kind: RoomEventKind = RoomEventKind.REMOVE_ADMIN

        override fun encode(): ByteArray {
            val writer = ByteWriter(64)
            writer.writeByte(kind.wireValue)
            writer.writeString(targetAccountId.id)
            WireExtensions.writeTrailing(writer, emptyList(), unknownExtensions)
            return writer.toByteArray()
        }

        companion object {
            fun decode(bytes: ByteArray): RemoveAdmin {
                val reader = ByteReader(bytes)
                require(reader.readByte() == RoomEventKind.REMOVE_ADMIN.wireValue) {
                    "Expected REMOVE_ADMIN event kind"
                }
                val targetAccountId = AccountId(reader.readString())
                val unknownExtensions = WireExtensions.readTrailing(reader)
                reader.requireFullyRead()
                return RemoveAdmin(targetAccountId, unknownExtensions)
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
            }
        }
    }
}

internal enum class RoomEventKind(val wireValue: Byte) {
    ROOM_CREATED(1),
    MEMBER_ADD(2),
    MEMBER_REMOVE(3),
    ADD_ADMIN(4),
    REMOVE_ADMIN(5);

    companion object {
        /** The kind written as [value], or null for a kind this version does not know. */
        fun fromWireValue(value: Byte): RoomEventKind? = entries.firstOrNull { it.wireValue == value }
    }
}
