package org.yapyap.protocol.envelopes

import org.yapyap.protocol.AccountId
import org.yapyap.protocol.ByteReader
import org.yapyap.protocol.ByteWriter
import org.yapyap.protocol.MAX_WIRE_ID_LIST
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.MessagePayloadFamily
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.SpaceId
import org.yapyap.protocol.SpaceOfferPayloadType
import kotlin.uuid.Uuid

/**
 * The space-offer family: a hint, not history. An offer tells a prospective member which frontiers of a space's
 * control room and rooms to fetch and whom to ask. It shares the MESSAGE envelope's protection and framing, is never
 * a DAG payload, and carries nothing the receiver trusts: what it names is pulled and verified through the
 * ordinary sync path. Routing carries it without reading it.
 *
 * A type byte this version does not know decodes to [Unknown], which the receiver acknowledges and drops.
 */
internal sealed interface SpaceOfferPayload : MessagePayload {
    override val family: MessagePayloadFamily get() = MessagePayloadFamily.SPACE_OFFER

    companion object {
        /** Reads the family and type bytes, then runs the type's own decode. */
        fun decode(bytes: ByteArray): SpaceOfferPayload {
            val reader = ByteReader(bytes)
            require(MessagePayloadFamily.fromWireValue(reader.readByte()) == MessagePayloadFamily.SPACE_OFFER) {
                "Expected SPACE_OFFER payload family"
            }
            return when (SpaceOfferPayloadType.fromWireValue(reader.readByte())) {
                SpaceOfferPayloadType.OFFER -> Offer.decode(bytes)
                null -> Unknown(bytes)
            }
        }
    }

    /** The frontier of [roomId] the offer names: the nodes to fetch to hold the room up to the invitation. */
    data class RoomParents(val roomId: RoomId, val parents: List<MessageId>) {
        init {
            require(parents.size <= MAX_WIRE_ID_LIST) { "room parents exceed $MAX_WIRE_ID_LIST" }
        }
    }

    /**
     * An invitation to a space: [controlParents] are the control room's frontier including the invite,
     * [roomParents] the frontier of each linked room, [candidates] the accounts worth asking, and [nameHint] the
     * space's name for display before anything is fetched. Its envelope id is fresh per offer.
     */
    data class Offer(
        val spaceId: SpaceId,
        val controlParents: List<MessageId>,
        val roomParents: List<RoomParents>,
        val candidates: List<AccountId>,
        val nameHint: String?,
        val unknownExtensions: List<WireExtension> = emptyList(),
    ) : SpaceOfferPayload {
        init {
            require(controlParents.size <= MAX_WIRE_ID_LIST) { "control parents exceed $MAX_WIRE_ID_LIST" }
            require(roomParents.size <= MAX_WIRE_ID_LIST) { "room parents exceed $MAX_WIRE_ID_LIST" }
            require(candidates.size <= MAX_WIRE_ID_LIST) { "candidates exceed $MAX_WIRE_ID_LIST" }
            require(nameHint == null || nameHint.encodeToByteArray().size <= MetadataBounds.MAX_NAME_BYTES) {
                "name hint exceeds ${MetadataBounds.MAX_NAME_BYTES} bytes"
            }
        }

        override val contentId: Uuid = Uuid.random()
        val offerType: SpaceOfferPayloadType = SpaceOfferPayloadType.OFFER

        override fun encode(): ByteArray {
            val writer = ByteWriter(64)
            writer.writeByte(family.wireValue.toInt())
            writer.writeByte(offerType.wireValue.toInt())
            writer.writeUuid(spaceId.roomId.value)
            writer.writeInt(controlParents.size)
            controlParents.forEach { writer.writeMessageId(it) }
            writer.writeInt(roomParents.size)
            roomParents.forEach { room ->
                writer.writeUuid(room.roomId.value)
                writer.writeInt(room.parents.size)
                room.parents.forEach { writer.writeMessageId(it) }
            }
            writer.writeInt(candidates.size)
            candidates.forEach { writer.writeString(it.id) }
            writer.writeNullableString(nameHint)
            WireExtensions.writeTrailing(writer, emptyList(), unknownExtensions)
            return writer.toByteArray()
        }

        companion object {
            private const val MIN_ROOM_PARENTS_BYTES: Int = Uuid.SIZE_BYTES + 4
            private const val MIN_ACCOUNT_BYTES: Int = 2

            fun decode(bytes: ByteArray): Offer {
                val reader = ByteReader(bytes)
                require(MessagePayloadFamily.fromWireValue(reader.readByte()) == MessagePayloadFamily.SPACE_OFFER) {
                    "Expected SPACE_OFFER payload family"
                }
                require(SpaceOfferPayloadType.fromWireValue(reader.readByte()) == SpaceOfferPayloadType.OFFER) {
                    "Expected OFFER payload type"
                }
                val spaceId = SpaceId(RoomId(reader.readUuid()))
                val controlParents = reader.readMessageIdList(MAX_WIRE_ID_LIST)
                val roomParents = List(reader.readCount(MAX_WIRE_ID_LIST, MIN_ROOM_PARENTS_BYTES)) {
                    RoomParents(RoomId(reader.readUuid()), reader.readMessageIdList(MAX_WIRE_ID_LIST))
                }
                val candidates = List(reader.readCount(MAX_WIRE_ID_LIST, MIN_ACCOUNT_BYTES)) {
                    AccountId(reader.readString())
                }
                val nameHint = reader.readBoundedNullableString(MetadataBounds.MAX_NAME_BYTES)
                val extensions = WireExtensions.readTrailing(reader)
                reader.requireFullyRead()
                return Offer(spaceId, controlParents, roomParents, candidates, nameHint, extensions)
            }
        }
    }

    /**
     * An offer type this version does not know. The bytes are kept; the receiver acknowledges the packet and drops
     * the offer, so a newer writer's offers neither fail nor pile up. Never built locally.
     */
    class Unknown(bytes: ByteArray) : SpaceOfferPayload {
        private val bytes: ByteArray = bytes.copyOf()

        override val contentId: Uuid = Uuid.random()

        override fun encode(): ByteArray = bytes.copyOf()

        override fun equals(other: Any?): Boolean = other is Unknown && bytes.contentEquals(other.bytes)

        override fun hashCode(): Int = bytes.contentHashCode()

        override fun toString(): String = "Unknown(${bytes.size} bytes)"
    }
}
