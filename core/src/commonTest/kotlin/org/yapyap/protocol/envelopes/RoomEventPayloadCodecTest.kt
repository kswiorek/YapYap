package org.yapyap.protocol.envelopes

import org.yapyap.orchestrator.dag.RoomCreatedDraft
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomType
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class RoomEventPayloadCodecTest {
    private val extensionBlock = byteArrayOf(0, 1, 0x40, 0x00, 0, 2, 7, 9)
    private val unknownTags = listOf(WireExtension(0x4000, byteArrayOf(7, 9)))

    private val everyKind: List<RoomEventPayload> = listOf(
        RoomEventPayload.RoomCreated(listOf(AccountId("a")), "room", RoomType.TEXT_CHANNEL, null),
        RoomEventPayload.MemberAdd(AccountId("a")),
        RoomEventPayload.MemberRemove(AccountId("a"), AccountId("b")),
        RoomEventPayload.AddAdmin(AccountId("a")),
        RoomEventPayload.RemoveAdmin(AccountId("a")),
    )

    private fun RoomEventPayload.unknownExtensions(): List<WireExtension> = when (this) {
        is RoomEventPayload.RoomCreated -> unknownExtensions
        is RoomEventPayload.MemberAdd -> unknownExtensions
        is RoomEventPayload.MemberRemove -> unknownExtensions
        is RoomEventPayload.AddAdmin -> unknownExtensions
        is RoomEventPayload.RemoveAdmin -> unknownExtensions
        is RoomEventPayload.Unknown -> error("not a known kind")
    }

    private fun roomCreatedWithTypeByte(type: Byte): ByteArray {
        val bytes = RoomEventPayload.RoomCreated(emptyList(), "room", RoomType.TEXT_CHANNEL, null).encode()
        // the room type is followed only by the absent-spaceId flag
        return bytes.copyOf().also { it[it.size - 2] = type }
    }

    @Test
    fun decode_unknownKindByte_yieldsUnknownThatEncodesBack() {
        val bytes = byteArrayOf(0x55, 1, 2, 3)

        val decoded = RoomEventPayload.decode(bytes)

        assertIs<RoomEventPayload.Unknown>(decoded)
        assertEquals(0x55.toByte(), decoded.kindWire)
        assertContentEquals(bytes, decoded.encode())
        assertEquals(RoomEventPayload.Unknown(0x55, bytes), decoded)
    }

    @Test
    fun decode_bodyWithUnknownExtensions_roundTripsByteForByte() {
        everyKind.forEach { event ->
            val bytes = event.encode() + extensionBlock

            val decoded = RoomEventPayload.decode(bytes)

            assertContentEquals(bytes, decoded.encode(), event::class.simpleName)
            assertEquals(unknownTags, decoded.unknownExtensions(), event::class.simpleName)
        }
    }

    @Test
    fun decode_bodyWithoutExtensionBlock_hasNoUnknownExtensions() {
        everyKind.forEach { event ->
            val decoded = RoomEventPayload.decode(event.encode())

            assertEquals(emptyList(), decoded.unknownExtensions(), event::class.simpleName)
            assertContentEquals(event.encode(), decoded.encode(), event::class.simpleName)
        }
    }

    @Test
    fun decode_explicitEmptyExtensionBlock_fails() {
        everyKind.forEach { event ->
            assertFailsWith<IllegalArgumentException>(event::class.simpleName) {
                RoomEventPayload.decode(event.encode() + byteArrayOf(0, 0))
            }
        }
    }

    @Test
    fun roomCreatedDecode_unknownRoomTypeByte_yieldsUnsupported() {
        listOf<Byte>(0x40, 3).forEach { type ->
            val decoded = RoomEventPayload.RoomCreated.decode(roomCreatedWithTypeByte(type))

            assertEquals(RoomType.UNSUPPORTED, decoded.roomType, "type $type")
        }
    }

    @Test
    fun roomCreatedEncode_unsupportedRoomType_fails() {
        val event = RoomEventPayload.RoomCreated(emptyList(), "room", RoomType.UNSUPPORTED, null)

        assertFailsWith<IllegalArgumentException> { event.encode() }
    }

    @Test
    fun roomCreatedDraft_unsupportedRoomType_fails() {
        assertFailsWith<IllegalArgumentException> {
            RoomCreatedDraft(emptySet(), "room", RoomType.UNSUPPORTED)
        }
    }
}
