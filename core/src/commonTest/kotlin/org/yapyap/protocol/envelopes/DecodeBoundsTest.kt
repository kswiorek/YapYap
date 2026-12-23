package org.yapyap.protocol.envelopes

import org.yapyap.protocol.AccessBits
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.ByteReader
import org.yapyap.protocol.ByteWriter
import org.yapyap.protocol.MAX_ACCESS_BIT_BYTES
import org.yapyap.protocol.MAX_CALL_WATCHING
import org.yapyap.protocol.MAX_DECLINED_CALLS
import org.yapyap.protocol.MAX_PING_ROOMS
import org.yapyap.protocol.MAX_ROOM_CREATED_MEMBERS
import org.yapyap.protocol.MAX_WIRE_ID_LIST
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.MessagePayloadFamily
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId
import org.yapyap.protocol.SpaceOfferPayloadType
import org.yapyap.protocol.SyncId
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** Count prefixes from the wire are bounded before anything is allocated: huge, negative and past-the-frame counts are decode errors. */
class DecodeBoundsTest {
    private fun id() = MessageId(Uuid.random())

    private fun ByteArray.withShortAt(offset: Int, value: Int): ByteArray {
        val out = copyOf()
        out[offset] = (value ushr 8).toByte()
        out[offset + 1] = value.toByte()
        return out
    }

    private fun ByteArray.withIntAt(offset: Int, value: Int): ByteArray {
        val out = copyOf()
        for (i in 0 until 4) out[offset + i] = (value ushr (24 - 8 * i)).toByte()
        return out
    }

    private fun assertEveryBadCountFails(bytes: ByteArray, countOffset: Int, decode: (ByteArray) -> Any) {
        for (bad in listOf(Int.MAX_VALUE, 0x10000000, -1, Int.MIN_VALUE, MAX_WIRE_ID_LIST + 1)) {
            assertFailsWith<IllegalArgumentException>("count $bad") { decode(bytes.withIntAt(countOffset, bad)) }
        }
    }

    // --- ByteReader

    @Test
    fun readMessageIdList_validCount_readsIds() {
        val ids = List(3) { id() }
        val writer = ByteWriter(64)
        writer.writeInt(ids.size)
        ids.forEach { writer.writeMessageId(it) }

        assertEquals(ids, ByteReader(writer.toByteArray()).readMessageIdList(MAX_WIRE_ID_LIST))
    }

    @Test
    fun readMessageIdList_countAboveMax_fails() {
        val writer = ByteWriter(64)
        writer.writeInt(3)
        repeat(3) { writer.writeMessageId(id()) }

        assertFailsWith<IllegalArgumentException> { ByteReader(writer.toByteArray()).readMessageIdList(2) }
    }

    @Test
    fun readMessageIdList_negativeCount_fails() {
        val writer = ByteWriter(8)
        writer.writeInt(-5)

        assertFailsWith<IllegalArgumentException> { ByteReader(writer.toByteArray()).readMessageIdList(10) }
    }

    @Test
    fun readMessageIdList_countPastTheRemainingBytes_failsWithoutAllocating() {
        val writer = ByteWriter(32)
        writer.writeInt(MAX_WIRE_ID_LIST)
        writer.writeMessageId(id())

        assertFailsWith<IllegalArgumentException> { ByteReader(writer.toByteArray()).readMessageIdList(MAX_WIRE_ID_LIST) }
    }

    // --- per site

    @Test
    fun syncRequestDecode_missingIdCountOutOfBounds_fails() {
        val bytes = SyncPayload.Request(RoomId(Uuid.random()), SyncId(Uuid.random()), listOf(id()), listOf(id())).encode()

        assertEveryBadCountFails(bytes, countOffset = 2 + 16 + 16) { SyncPayload.Request.decode(it) }
    }

    @Test
    fun syncRequestDecode_knownIdCountOutOfBounds_fails() {
        val bytes = SyncPayload.Request(RoomId(Uuid.random()), SyncId(Uuid.random()), listOf(id()), listOf(id())).encode()

        assertEveryBadCountFails(bytes, countOffset = 2 + 16 + 16 + 4 + 16) { SyncPayload.Request.decode(it) }
    }

    @Test
    fun pingDecode_roomCountOutOfBounds_fails() {
        val bytes = SystemPayload.Ping(Uuid.random(), false, 0.5, listOf(RoomId(Uuid.random()) to listOf(id()))).encode()
        val countOffset = 1 + 16 + 1 + 1

        for (bad in listOf(Int.MAX_VALUE, -1, MAX_PING_ROOMS + 1)) {
            assertFailsWith<IllegalArgumentException>("rooms $bad") {
                SystemPayload.Ping.decode(bytes.withIntAt(countOffset, bad))
            }
        }
    }

    @Test
    fun pingDecode_tipCountOutOfBounds_fails() {
        val bytes = SystemPayload.Ping(Uuid.random(), false, 0.5, listOf(RoomId(Uuid.random()) to listOf(id()))).encode()

        assertEveryBadCountFails(bytes, countOffset = 1 + 16 + 1 + 1 + 4 + 16) { SystemPayload.Ping.decode(it) }
    }

    @Test
    fun callPresenceDecode_watchingCountOutOfBounds_fails() {
        val bytes = SystemPayload.CallPresence(
            roomId = RoomId(Uuid.random()),
            state = CallPresenceState.JOINED,
            joinedAgoMillis = 0L,
            flags = CallFlags(),
            watching = emptyList(),
            intervalMillis = 15_000,
            sentAt = Instant.fromEpochMilliseconds(1_000L),
        ).encode()
        val countOffset = 1 + 16 + 1 + 8 + 1

        for (bad in listOf(Int.MAX_VALUE, -1, MAX_CALL_WATCHING + 1)) {
            assertFailsWith<IllegalArgumentException>("watching $bad") {
                SystemPayload.CallPresence.decode(bytes.withIntAt(countOffset, bad))
            }
        }
    }

    @Test
    fun ownDeviceStateDecode_declinedCountOutOfBounds_fails() {
        val bytes = SystemPayload.OwnDeviceState(active = true, declinedCalls = emptySet()).encode()

        for (bad in listOf(Int.MAX_VALUE, -1, MAX_DECLINED_CALLS + 1)) {
            assertFailsWith<IllegalArgumentException>("declined $bad") {
                SystemPayload.OwnDeviceState.decode(bytes.withIntAt(1 + 1, bad))
            }
        }
    }

    @Test
    fun roomCreatedDecode_memberCountOutOfBounds_fails() {
        val bytes = RoomEventPayload.RoomCreated(listOf(AccountId("a")), "room", RoomType.TEXT_CHANNEL, null).encode()

        for (bad in listOf(Int.MAX_VALUE, -1, MAX_ROOM_CREATED_MEMBERS + 1)) {
            assertFailsWith<IllegalArgumentException>("members $bad") {
                RoomEventPayload.RoomCreated.decode(bytes.withIntAt(1, bad))
            }
        }
    }

    @Test
    fun roomCreatedDecode_trailingBlockCountPastTheRemainingBytes_fails() {
        val bytes =
            RoomEventPayload.MemberAdd(AccountId("a")).encode() + byteArrayOf(0xff.toByte(), 0xff.toByte(), 0, 1)

        assertFailsWith<IllegalArgumentException> { RoomEventPayload.MemberAdd.decode(bytes) }
    }

    @Test
    fun globalEventDecode_trailingBlockCountPastTheRemainingBytes_fails() {
        val bytes =
            GlobalEventPayload.GrantAdmin(AccountId("a")).encode() + byteArrayOf(0xff.toByte(), 0xff.toByte(), 0, 1)

        assertFailsWith<IllegalArgumentException> { GlobalEventPayload.GrantAdmin.decode(bytes) }
    }

    @Test
    fun updateAccountMetadataDecode_entryCountPastTheRemainingBytes_fails() {
        val bytes = GlobalEventPayload.UpdateAccountMetadata(listOf(MetadataEntry("name", "Ada")), emptyList()).encode()
        val countOffset = 1

        for (bad in listOf(0xffff, 4)) {
            assertFailsWith<IllegalArgumentException>("entries $bad") {
                GlobalEventPayload.UpdateAccountMetadata.decode(bytes.withShortAt(countOffset, bad))
            }
        }
    }

    @Test
    fun updateAccountMetadataDecode_mediaCountPastTheRemainingBytes_fails() {
        val bytes = GlobalEventPayload.UpdateAccountMetadata(emptyList(), listOf(MediaEntry("avatar", null))).encode()
        val countOffset = 1 + 2

        for (bad in listOf(0xffff, 4)) {
            assertFailsWith<IllegalArgumentException>("media $bad") {
                GlobalEventPayload.UpdateAccountMetadata.decode(bytes.withShortAt(countOffset, bad))
            }
        }
    }

    @Test
    fun updateAccountMetadataDecode_sixtyFiveByteKey_fails() {
        val bytes = GlobalEventPayload.UpdateAccountMetadata(
            listOf(MetadataEntry("k".repeat(MetadataBounds.MAX_KEY_BYTES + 1), "v")),
            emptyList(),
        ).encode()

        assertFailsWith<IllegalArgumentException> { GlobalEventPayload.UpdateAccountMetadata.decode(bytes) }
    }

    @Test
    fun settingSetDecode_valueOverTheBound_fails() {
        val bytes = RoomEventPayload.SettingSet("k", "v".repeat(SettingKeys.MAX_VALUE_BYTES + 1)).encode()

        assertFailsWith<IllegalArgumentException> { RoomEventPayload.SettingSet.decode(bytes) }
    }

    @Test
    fun settingSetDecode_valueAtTheBound_decodes() {
        val value = "v".repeat(SettingKeys.MAX_VALUE_BYTES)

        assertEquals(value, RoomEventPayload.SettingSet.decode(RoomEventPayload.SettingSet("k", value).encode()).value)
    }

    @Test
    fun spaceRoomSettingSetDecode_valueOverTheBound_fails() {
        val bytes = RoomEventPayload.SpaceRoomSettingSet(
            RoomId(Uuid.random()),
            "k",
            "v".repeat(SettingKeys.MAX_VALUE_BYTES + 1),
        ).encode()

        assertFailsWith<IllegalArgumentException> { RoomEventPayload.SpaceRoomSettingSet.decode(bytes) }
    }

    @Test
    fun roomCreated_moreMembersThanTheBound_isRejectedAtConstruction() {
        val members = List(MAX_ROOM_CREATED_MEMBERS + 1) { AccountId("m$it") }

        assertFailsWith<IllegalArgumentException> {
            RoomEventPayload.RoomCreated(members, "room", RoomType.TEXT_CHANNEL, null)
        }
    }

    @Test
    fun dagFrameDecode_prevIdCountOutOfBounds_fails() {
        val account = AccountId("author-account")
        val device = PeerId("author-device")
        val node = DagPayload.Text(
            messageId = id(),
            roomId = RoomId(Uuid.random()),
            senderAccountId = account,
            authorDeviceId = device,
            prevIds = listOf(id()),
            createdAt = epochSeconds(1_700_000_042L),
            text = "hi",
            authorSignature = byteArrayOf(1, 2, 3),
        )
        val countOffset = 1 + 1 + 1 + 16 + 16 + 2 + account.id.length + 2 + device.id.length

        assertEveryBadCountFails(node.encode(), countOffset) { DagPayload.decode(it) }
    }

    @Test
    fun reactionDecode_sixtyFiveByteKey_fails() {
        val header = DagPayload.Reaction(
            messageId = id(),
            roomId = RoomId(Uuid.random()),
            senderAccountId = AccountId("author-account"),
            authorDeviceId = PeerId("author-device"),
            prevIds = listOf(id()),
            createdAt = epochSeconds(1_700_000_042L),
            target = id(),
            key = "k",
            op = MarkOp.ADD,
            authorSignature = byteArrayOf(1, 2, 3),
        )
        val body = ByteWriter(128).apply {
            writeMessageId(id())
            writeString("k".repeat(MAX_REACTION_KEY_BYTES + 1))
            writeByte(MarkOp.ADD.wireValue)
            writeShort(0)
        }.toByteArray()

        assertFailsWith<IllegalArgumentException> {
            DagPayload.decode(
                header.encodeNode(
                    DagPayload.CURRENT_BODY_VERSION,
                    body
                )
            )
        }
    }

    @Test
    fun markDecode_unknownOp_fails() {
        val reaction = DagPayload.Reaction(
            messageId = id(),
            roomId = RoomId(Uuid.random()),
            senderAccountId = AccountId("author-account"),
            authorDeviceId = PeerId("author-device"),
            prevIds = listOf(id()),
            createdAt = epochSeconds(1_700_000_042L),
            target = id(),
            key = "k",
            op = MarkOp.ADD,
            authorSignature = byteArrayOf(1, 2, 3),
        )
        val pin = DagPayload.Pin(
            messageId = id(),
            roomId = RoomId(Uuid.random()),
            senderAccountId = AccountId("author-account"),
            authorDeviceId = PeerId("author-device"),
            prevIds = listOf(id()),
            createdAt = epochSeconds(1_700_000_042L),
            target = id(),
            op = MarkOp.ADD,
            authorSignature = byteArrayOf(1, 2, 3),
        )
        val unknownOp = 3.toByte()
        val reactionBody = ByteWriter(64).apply {
            writeMessageId(id())
            writeString("k")
            writeByte(unknownOp)
            writeShort(0)
        }.toByteArray()
        val pinBody = ByteWriter(32).apply {
            writeMessageId(id())
            writeByte(unknownOp)
            writeShort(0)
        }.toByteArray()

        assertFailsWith<IllegalArgumentException> {
            DagPayload.decode(reaction.encodeNode(DagPayload.CURRENT_BODY_VERSION, reactionBody))
        }
        assertFailsWith<IllegalArgumentException> {
            DagPayload.decode(pin.encodeNode(DagPayload.CURRENT_BODY_VERSION, pinBody))
        }
    }

    @Test
    fun accessBitsDecode_countOverTheBound_fails() {
        val count = MAX_ACCESS_BIT_BYTES + 1
        val bytes = byteArrayOf(count.toByte()) + ByteArray(count) { 1 }

        assertFailsWith<IllegalArgumentException> { AccessBits.decode(ByteReader(bytes)) }
    }

    // --- read state

    private fun readState() = ReadStatePayload(listOf(ReadStatePayload.RoomTips(RoomId(Uuid.random()), listOf(id()), baselineKnown = true)))

    @Test
    fun readStateDecode_roomCountOutOfBounds_fails() =
        assertEveryBadCountFails(readState().encode(), countOffset = 1) { ReadStatePayload.decode(it) }

    @Test
    fun readStateDecode_tipCountOutOfBounds_fails() =
        assertEveryBadCountFails(readState().encode(), countOffset = 1 + 4 + 16 + 1) { ReadStatePayload.decode(it) }

    // --- space offer

    private fun spaceOffer() = SpaceOfferPayload.Offer(
        spaceId = SpaceId(RoomId(Uuid.random())),
        controlParents = listOf(id()),
        roomParents = listOf(SpaceOfferPayload.RoomParents(RoomId(Uuid.random()), listOf(id()))),
        candidates = listOf(AccountId("a")),
        nameHint = null,
    )

    @Test
    fun spaceOfferDecode_controlParentCountOutOfBounds_fails() =
        assertEveryBadCountFails(spaceOffer().encode(), countOffset = 2 + 16) { SpaceOfferPayload.Offer.decode(it) }

    @Test
    fun spaceOfferDecode_roomCountOutOfBounds_fails() =
        assertEveryBadCountFails(spaceOffer().encode(), countOffset = 2 + 16 + 4 + 16) {
            SpaceOfferPayload.Offer.decode(
                it
            )
        }

    @Test
    fun spaceOfferDecode_roomParentCountOutOfBounds_fails() =
        assertEveryBadCountFails(spaceOffer().encode(), countOffset = 2 + 16 + 4 + 16 + 4 + 16) {
            SpaceOfferPayload.Offer.decode(it)
        }

    @Test
    fun spaceOfferDecode_candidateCountOutOfBounds_fails() =
        assertEveryBadCountFails(spaceOffer().encode(), countOffset = 2 + 16 + 4 + 16 + 4 + 16 + 4 + 16) {
            SpaceOfferPayload.Offer.decode(it)
        }

    @Test
    fun spaceOfferDecode_nameHintOverBound_fails() {
        val writer = ByteWriter(64)
        writer.writeByte(MessagePayloadFamily.SPACE_OFFER.wireValue.toInt())
        writer.writeByte(SpaceOfferPayloadType.OFFER.wireValue.toInt())
        writer.writeUuid(Uuid.random())
        repeat(3) { writer.writeInt(0) }
        writer.writeString("x".repeat(MetadataBounds.MAX_NAME_BYTES + 1))

        assertFailsWith<IllegalArgumentException> { SpaceOfferPayload.Offer.decode(writer.toByteArray()) }
    }

    @Test
    fun spaceOfferConstruction_listOverBound_fails() {
        assertFailsWith<IllegalArgumentException> {
            SpaceOfferPayload.Offer(
                SpaceId(RoomId(Uuid.random())),
                List(MAX_WIRE_ID_LIST + 1) { id() },
                emptyList(),
                emptyList(),
                null,
            )
        }
    }
}
