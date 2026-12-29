package org.yapyap.protocol.envelopes

import org.yapyap.protocol.AccountId
import org.yapyap.protocol.ByteReader
import org.yapyap.protocol.ByteWriter
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.ShownStatus
import org.yapyap.protocol.SpaceId
import org.yapyap.protocol.SpaceRailEntry
import kotlin.time.Instant

/**
 * One private setting of an account and its value (docs/modules/self-room.md §3), carried by
 * [RoomEventPayload.AccountSettingsSet].
 *
 * Wire form: a kind byte, the length of the value (u16) and the value. The length lets a version that does not know
 * a kind read past it ([Unknown]). A value that needs another form gets a new kind.
 */
internal sealed interface AccountSetting {
    /** What the setting is about: a later setting with the same key replaces it. Null for one that says nothing here. */
    val key: String?

    /** False when it only takes an earlier value back, which leaves nothing to store. */
    val isSet: Boolean

    /** What the user keeps [roomId] as, or no longer does. */
    data class RoomFlagSet(val flag: RoomFlag, val roomId: RoomId, val on: Boolean) : AccountSetting {
        override val key: String get() = "room.${flag.name.lowercase()}.$roomId"
        override val isSet: Boolean get() = on
    }

    /** The user's order of their spaces, whole. */
    data class SpaceRail(val entries: List<SpaceRailEntry>) : AccountSetting {
        init {
            val folders = entries.filterIsInstance<SpaceRailEntry.Folder>()
            require(entries.size - folders.size + folders.sumOf { it.spaces.size } <= MAX_RAIL_SPACES) {
                "a rail holds at most $MAX_RAIL_SPACES spaces"
            }
            require(folders.size <= MAX_RAIL_FOLDERS) { "a rail holds at most $MAX_RAIL_FOLDERS folders" }
            require(folders.all { folder ->
                listOf(folder.id, folder.name.orEmpty(), folder.colour.orEmpty())
                    .all { it.encodeToByteArray().size <= MAX_FOLDER_TEXT_BYTES }
            }) { "a folder's text exceeds $MAX_FOLDER_TEXT_BYTES bytes" }
        }

        override val key: String get() = "rail"
        override val isSet: Boolean get() = true
    }

    /** For how many days a further request of an account whose request was declined is held back. */
    data class FriendRequestCooldown(val days: Int) : AccountSetting {
        init {
            require(days in 0..WireExtension.MAX_U16) { "cooldown of $days days out of range" }
        }

        override val key: String get() = "friends.cooldown"
        override val isSet: Boolean get() = true
    }

    /** The user has seen the friend request [accountId] sent at [sentAt]. */
    data class FriendRequestSeen(val accountId: AccountId, val sentAt: Instant) : AccountSetting {
        override val key: String get() = "friends.seen.${accountId.id}"
        override val isSet: Boolean get() = true
    }

    /** What the user chose to be shown to others as; [ShownStatus.ONLINE] is the automatic one, and takes a choice back. */
    data class ChosenStatus(val status: ShownStatus) : AccountSetting {
        override val key: String get() = "status"
        override val isSet: Boolean get() = status != ShownStatus.ONLINE
    }

    /** A setting of a kind, or with a status, this version does not know; read again from the log once an update knows it. */
    class Unknown(val kindWire: Byte, value: ByteArray) : AccountSetting {
        val value: ByteArray = value.copyOf()
        override val key: String? get() = null
        override val isSet: Boolean get() = false

        override fun equals(other: Any?): Boolean =
            other is Unknown && kindWire == other.kindWire && value.contentEquals(other.value)

        override fun hashCode(): Int = 31 * kindWire + value.contentHashCode()

        override fun toString(): String = "Unknown(kindWire=$kindWire, ${value.size} bytes)"
    }

    fun write(writer: ByteWriter) {
        val body = ByteWriter(32)
        val kind = when (this) {
            is RoomFlagSet -> {
                body.writeUuid(roomId.value)
                body.writeByte(if (on) 1 else 0)
                flag.wireValue
            }

            is SpaceRail -> {
                writeRail(body, entries)
                KIND_RAIL
            }

            is FriendRequestCooldown -> {
                body.writeShort(days)
                KIND_COOLDOWN
            }

            is FriendRequestSeen -> {
                body.writeString(accountId.id)
                body.writeLong(sentAt.toEpochMilliseconds())
                KIND_SEEN
            }

            is ChosenStatus -> {
                body.writeByte(status.wireValue)
                KIND_STATUS
            }

            is Unknown -> {
                body.writeBytes(value)
                kindWire
            }
        }
        val bytes = body.toByteArray()
        writer.writeByte(kind)
        writer.writeShort(bytes.size)
        writer.writeBytes(bytes)
    }

    companion object {
        /** Smallest encoded setting: its kind and an empty value. */
        const val MIN_BYTES: Int = 1 + 2

        // Together these keep a rail within the u16 length of a value.
        const val MAX_RAIL_SPACES: Int = 512
        const val MAX_RAIL_FOLDERS: Int = 64
        const val MAX_FOLDER_TEXT_BYTES: Int = 256

        private const val KIND_RAIL: Byte = 4
        private const val KIND_COOLDOWN: Byte = 5
        private const val KIND_SEEN: Byte = 6
        private const val KIND_STATUS: Byte = 7

        private const val ENTRY_SPACE = 0
        private const val ENTRY_FOLDER = 1

        fun read(reader: ByteReader): AccountSetting {
            val kind = reader.readByte()
            val length = reader.readShort()
            require(length <= reader.remaining) { "setting of $length bytes exceeds the remaining bytes" }
            val bytes = reader.readBytes(length)
            val value = ByteReader(bytes)
            val flag = RoomFlag.fromWireValue(kind)
            val setting = when {
                flag != null -> RoomFlagSet(flag, RoomId(value.readUuid()), value.readFlag())
                kind == KIND_RAIL -> SpaceRail(readRail(value))
                kind == KIND_COOLDOWN -> FriendRequestCooldown(value.readShort())
                kind == KIND_SEEN -> FriendRequestSeen(
                    AccountId(value.readString()),
                    Instant.fromEpochMilliseconds(value.readLong()),
                )

                kind == KIND_STATUS -> ChosenStatus(ShownStatus.fromWireValue(value.readByte()) ?: return Unknown(kind, bytes))
                else -> return Unknown(kind, bytes)
            }
            value.requireFullyRead()
            return setting
        }

        private fun writeRail(writer: ByteWriter, entries: List<SpaceRailEntry>) {
            writer.writeInt(entries.size)
            entries.forEach { entry ->
                when (entry) {
                    is SpaceRailEntry.Space -> {
                        writer.writeByte(ENTRY_SPACE)
                        writer.writeUuid(entry.spaceId.roomId.value)
                    }

                    is SpaceRailEntry.Folder -> {
                        writer.writeByte(ENTRY_FOLDER)
                        writer.writeString(entry.id)
                        writer.writeNullableString(entry.name)
                        writer.writeNullableString(entry.colour)
                        writer.writeInt(entry.spaces.size)
                        entry.spaces.forEach { writer.writeUuid(it.roomId.value) }
                    }
                }
            }
        }

        private fun readRail(reader: ByteReader): List<SpaceRailEntry> =
            List(reader.readCount(MAX_RAIL_SPACES + MAX_RAIL_FOLDERS, 1)) {
                when (val kind = reader.readByte().toInt()) {
                    ENTRY_SPACE -> SpaceRailEntry.Space(readSpaceId(reader))
                    ENTRY_FOLDER -> SpaceRailEntry.Folder(
                        id = reader.readBoundedString(MAX_FOLDER_TEXT_BYTES),
                        name = reader.readBoundedNullableString(MAX_FOLDER_TEXT_BYTES),
                        colour = reader.readBoundedNullableString(MAX_FOLDER_TEXT_BYTES),
                        spaces = List(reader.readCount(MAX_RAIL_SPACES, SPACE_ID_BYTES)) { readSpaceId(reader) },
                    )

                    else -> throw IllegalArgumentException("Not a rail entry: $kind")
                }
            }

        private const val SPACE_ID_BYTES = 16

        private fun readSpaceId(reader: ByteReader): SpaceId = SpaceId(RoomId(reader.readUuid()))
    }
}

/** What a user can keep a room as, with the kind byte its setting has on the wire. */
internal enum class RoomFlag(val wireValue: Byte) {
    /** Out of the lists: "archived" to the user for a standalone room, "hidden" for a room of a space. */
    HIDDEN(1),
    MUTED(2),
    PINNED(3);

    companion object {
        fun fromWireValue(value: Byte): RoomFlag? = entries.firstOrNull { it.wireValue == value }
    }
}
