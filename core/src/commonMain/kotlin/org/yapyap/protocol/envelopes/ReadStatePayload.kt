package org.yapyap.protocol.envelopes

import org.yapyap.protocol.ByteReader
import org.yapyap.protocol.ByteWriter
import org.yapyap.protocol.MAX_WIRE_ID_LIST
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.MessagePayloadFamily
import org.yapyap.protocol.RoomId
import kotlin.uuid.Uuid

/**
 * What the account has read, sent between its own devices (docs/modules/mobile/push-notifications.md §4.2): per room the read
 * tips, meaning those messages and everything before them. The receiver adds the tips to its own, so payloads may
 * arrive in any order and more than once. It shares the MESSAGE envelope's protection and framing and is never a DAG
 * payload.
 */
internal data class ReadStatePayload(
    val rooms: List<RoomTips>,
    val unknownExtensions: List<WireExtension> = emptyList(),
) : MessagePayload {
    init {
        require(rooms.isNotEmpty()) { "read state names no room" }
        require(rooms.size <= MAX_ROOMS) { "read state exceeds $MAX_ROOMS rooms" }
    }

    override val family: MessagePayloadFamily get() = MessagePayloadFamily.READ_STATE
    override val contentId: Uuid = Uuid.random()

    override fun encode(): ByteArray {
        val writer = ByteWriter(64)
        writer.writeByte(family.wireValue.toInt())
        writer.writeInt(rooms.size)
        rooms.forEach { room ->
            writer.writeUuid(room.roomId.value)
            writer.writeByte(if (room.baselineKnown) 1 else 0)
            writer.writeInt(room.tips.size)
            room.tips.forEach { writer.writeMessageId(it) }
        }
        WireExtensions.writeTrailing(writer, emptyList(), unknownExtensions)
        return writer.toByteArray()
    }

    /**
     * The read tips of [roomId]. With [baselineKnown] they are all the account has read there, as far as the sender
     * can tell, and none means nothing; otherwise the sender is new itself and does not know what was read before it.
     */
    data class RoomTips(val roomId: RoomId, val tips: List<MessageId>, val baselineKnown: Boolean) {
        init {
            require(tips.isNotEmpty() || baselineKnown) { "read state says nothing of a room" }
            require(tips.size <= MAX_WIRE_ID_LIST) { "read tips exceed $MAX_WIRE_ID_LIST" }
        }
    }

    companion object {
        /** Rooms in one payload; a device that has read more sends several. */
        const val MAX_ROOMS: Int = 256

        private const val MIN_ROOM_BYTES: Int = Uuid.SIZE_BYTES + 1 + 4

        fun decode(bytes: ByteArray): ReadStatePayload {
            val reader = ByteReader(bytes)
            require(MessagePayloadFamily.fromWireValue(reader.readByte()) == MessagePayloadFamily.READ_STATE) {
                "Expected READ_STATE payload family"
            }
            val rooms = List(reader.readCount(MAX_ROOMS, MIN_ROOM_BYTES)) {
                val roomId = RoomId(reader.readUuid())
                val baselineKnown = when (val flag = reader.readByte().toInt()) {
                    0 -> false
                    1 -> true
                    else -> throw IllegalArgumentException("Not a baseline flag: $flag")
                }
                RoomTips(roomId, reader.readMessageIdList(MAX_WIRE_ID_LIST), baselineKnown)
            }
            val extensions = WireExtensions.readTrailing(reader)
            reader.requireFullyRead()
            return ReadStatePayload(rooms, extensions)
        }
    }
}
