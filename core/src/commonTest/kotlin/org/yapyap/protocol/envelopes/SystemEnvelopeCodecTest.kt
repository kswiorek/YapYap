package org.yapyap.protocol.envelopes

import org.yapyap.protocol.AccountId
import org.yapyap.protocol.ByteReader
import org.yapyap.protocol.ByteWriter
import org.yapyap.protocol.MIN_CALL_VIDEO_SIDE
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PacketType
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.ShownStatus
import org.yapyap.protocol.SyncId
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlin.uuid.Uuid

class SystemEnvelopeCodecTest {

    private val samplePacketId = Uuid.random()

    @Test
    fun systemPayload_packetAck_encodeDecode_roundTrip() {
        val original = SystemPayload.PacketAck(
            packetId = samplePacketId,
            packetType = PacketType.MESSAGE,
        )
        val decoded = SystemPayload.PacketAck.decode(original.encode())
        assertPacketAckEquals(original, decoded)
    }

    @Test
    fun systemPayload_packetNack_encodeDecode_roundTrip() {
        val original = SystemPayload.PacketNack(
            packetId = samplePacketId,
            packetType = PacketType.FILE,
            reason = PacketNackReason.EXPIRED,
            reasonText = "ttl exceeded",
        )
        val decoded = SystemPayload.PacketNack.decode(original.encode())
        assertPacketNackEquals(original, decoded)
    }

    @Test
    fun systemPayload_packetNack_encodeDecode_nullReasonText_roundTrip() {
        val original = SystemPayload.PacketNack(
            packetId = samplePacketId,
            packetType = PacketType.SIGNAL,
            reason = PacketNackReason.WRONG_TARGET,
            reasonText = null,
        )
        val decoded = SystemPayload.PacketNack.decode(original.encode())
        assertPacketNackEquals(original, decoded)
    }

    @Test
    fun systemPayload_syncRequest_encodeDecode_roundTrip() {
        // Sync requests travel as sealed MESSAGE-family content now (envelope redesign §4),
        // not as SYSTEM. The codec itself is unchanged; the family moved.
        val original = SyncPayload.Request(
            roomId = RoomId(Uuid.random()),
            syncId = SyncId(Uuid.random()),
            missingIds = listOf(MessageId(Uuid.random()), MessageId(Uuid.random())),
            knownIds = listOf(MessageId(Uuid.random())),
        )
        val decoded = SyncPayload.Request.decode(original.encode())
        assertSyncRequestEquals(original, decoded)
    }

    @Test
    fun systemPayload_ping_encodeDecode_roundTrips() {
        fun ping(isReply: Boolean, availability: Double, vararg frontiers: Int) = SystemPayload.Ping(
            pingId = samplePacketId,
            isReply = isReply,
            selfReportedAvailability = availability,
            roomFrontiers = frontiers.map { tips -> RoomId(Uuid.random()) to List(tips) { MessageId(Uuid.random()) } },
        )
        assertRoundTrips(
            SystemPayload.Ping::encode,
            SystemPayload.Ping::decode,
            "probe with two rooms" to ping(false, 0.2, 2, 1),
            "probe with one room" to ping(false, 0.5, 1),
            "probe with no frontiers" to ping(false, 1.0),
            "reply with no frontiers" to ping(true, 0.8),
            assertSame = ::assertPingEquals,
        )
    }

    @Test
    fun systemPayload_typingIndicator_encodeDecode_roundTrip() {
        val original = SystemPayload.TypingIndicator(
            roomId = RoomId(Uuid.random()),
            intervalMillis = 3_000,
        )
        val decoded = SystemPayload.TypingIndicator.decode(original.encode())
        assertEquals(original, decoded)
    }

    @Test
    fun systemPayload_logOff_encodeDecode_roundTrip() {
        val decoded = SystemPayload.LogOff.decode(SystemPayload.LogOff.encode())
        assertEquals(SystemPayload.LogOff, decoded)
    }

    @Test
    fun systemPayload_callPresence_joinedWithAllFlagsAndWatching_encodeDecode_roundTrip() {
        val original = SystemPayload.CallPresence(
            roomId = RoomId(Uuid.random()),
            state = CallPresenceState.JOINED,
            joinedAgoMillis = 12_345L,
            flags = CallFlags(muted = true, deafened = true, camera = true, streaming = true),
            watching = listOf(
                CallWatch(AccountId("alice"), setOf(WatchedSource.CAMERA)),
                CallWatch(AccountId("bob"), setOf(WatchedSource.CAMERA, WatchedSource.SCREEN)),
            ),
            receiving = VideoLimit(MediaSize(1280, 720), maxFrameRate = 10, maxBitrate = Bitrate(200_000)),
            intervalMillis = 15_000,
            sentAt = Instant.fromEpochMilliseconds(1_000L),
        )
        val decoded = SystemPayload.CallPresence.decode(original.encode())
        assertEquals(original, decoded)
        assertContentEquals(original.encode(), decoded.encode())
        assertTrue(SystemPayload.decode(original.encode()) is SystemPayload.CallPresence)
    }

    @Test
    fun systemPayload_callPresence_leftWithEmptyWatching_encodeDecode_roundTrip() {
        val original = SystemPayload.CallPresence(
            roomId = RoomId(Uuid.random()),
            state = CallPresenceState.LEFT,
            joinedAgoMillis = 0L,
            flags = CallFlags(),
            watching = emptyList(),
            receiving = VideoLimit.NONE,
            intervalMillis = 15_000,
            sentAt = Instant.fromEpochMilliseconds(1_000L),
        )
        val decoded = SystemPayload.CallPresence.decode(original.encode())
        assertEquals(original, decoded)
    }

    @Test
    fun systemPayload_callPresence_decode_ignoresUnknownFlagBits() {
        val original = SystemPayload.CallPresence(
            roomId = RoomId(Uuid.random()),
            state = CallPresenceState.JOINED,
            joinedAgoMillis = 1L,
            flags = CallFlags(muted = true),
            watching = emptyList(),
            receiving = VideoLimit.NONE,
            intervalMillis = 15_000,
            sentAt = Instant.fromEpochMilliseconds(1_000L),
        )
        val encoded = original.encode().copyOf()
        // layout: kind(1) + roomId(16) + state(1) + joinedAgo(8) + flags(1) + ...
        encoded[1 + 16 + 1 + 8] = 0xE1.toByte()
        val decoded = SystemPayload.CallPresence.decode(encoded)
        assertEquals(CallFlags(muted = true), decoded.flags)
    }

    @Test
    fun systemPayload_callPresence_decode_rejectsUnknownStateByte() {
        val original = SystemPayload.CallPresence(
            roomId = RoomId(Uuid.random()),
            state = CallPresenceState.JOINED,
            joinedAgoMillis = 1L,
            flags = CallFlags(),
            watching = emptyList(),
            receiving = VideoLimit.NONE,
            intervalMillis = 15_000,
            sentAt = Instant.fromEpochMilliseconds(1_000L),
        )
        val encoded = original.encode().copyOf()
        encoded[1 + 16] = 9
        assertFailsWith<IllegalStateException> { SystemPayload.CallPresence.decode(encoded) }
    }

    @Test
    fun systemPayload_callPresence_decode_rejectsWatchEntryWithZeroSourcesByte() {
        val original = SystemPayload.CallPresence(
            roomId = RoomId(Uuid.random()),
            state = CallPresenceState.JOINED,
            joinedAgoMillis = 1L,
            flags = CallFlags(),
            watching = listOf(CallWatch(AccountId("alice"), setOf(WatchedSource.CAMERA))),
            receiving = VideoLimit.NONE,
            intervalMillis = 15_000,
            sentAt = Instant.fromEpochMilliseconds(1_000L),
        )
        val encoded = original.encode().copyOf()
        // sources byte follows the account string: kind(1) + roomId(16) + state(1) +
        // joinedAgo(8) + flags(1) + count(4) + strlen(2) + id bytes
        val sourcesOffset = 1 + 16 + 1 + 8 + 1 + 4 + 2 + "alice".length
        encoded[sourcesOffset] = 0
        assertFailsWith<IllegalArgumentException> { SystemPayload.CallPresence.decode(encoded) }
    }

    @Test
    fun systemPayload_callPresence_partOfTheLimitSet_encodeDecode_roundTrip() {
        for (receiving in listOf(VideoLimit(maxFrameRate = 5), VideoLimit(maxBitrate = Bitrate(1)), VideoLimit(MediaSize(16, 16)))) {
            val original = SystemPayload.CallPresence(
                roomId = RoomId(Uuid.random()),
                state = CallPresenceState.JOINED,
                joinedAgoMillis = 1L,
                flags = CallFlags(),
                watching = emptyList(),
                receiving = receiving,
                intervalMillis = 15_000,
                sentAt = Instant.fromEpochMilliseconds(1_000L),
            )
            assertEquals(original, SystemPayload.decode(original.encode()))
        }
    }

    /** The layout of the versions up to v0.4.2-beta3, which read no byte more and ignore the flags they don't know. */
    @Test
    fun systemPayload_callPresence_withoutLimits_isWhatOlderVersionsReadAndSend() {
        val room = Uuid.random()
        fun older(flags: Int) = ByteWriter(64).apply {
            writeByte(8)
            writeUuid(room)
            writeByte(CallPresenceState.JOINED.wireValue)
            writeLong(5)
            writeByte(flags.toByte())
            writeInt(1)
            writeString("alice")
            writeByte(1)
            writeInt(15_000)
            writeLong(1_000)
        }.toByteArray()
        val presence = SystemPayload.CallPresence(
            roomId = RoomId(room),
            state = CallPresenceState.JOINED,
            joinedAgoMillis = 5,
            flags = CallFlags(camera = true),
            watching = listOf(CallWatch(AccountId("alice"), setOf(WatchedSource.CAMERA))),
            intervalMillis = 15_000,
            sentAt = Instant.fromEpochMilliseconds(1_000L),
            receiving = null,
        )

        assertContentEquals(older(flags = 0x14), presence.encode())
        assertEquals(presence, SystemPayload.decode(presence.encode()))
        assertEquals(presence.copy(readsLimits = false), SystemPayload.decode(older(flags = 0x04)))
    }

    private fun limitOnTheWire(frameRate: Int, bitrate: Int): ByteArray = ByteWriter(32).apply {
        writeByte(1)
        writeInt(1280)
        writeInt(720)
        writeByte(1)
        writeInt(frameRate)
        writeByte(1)
        writeInt(bitrate)
    }.toByteArray()

    @Test
    fun videoLimit_writeTo_keepsTheLayoutOfV042Beta4() {
        val limit = VideoLimit(MediaSize(1280, 720), maxFrameRate = 10, maxBitrate = Bitrate(200_000))

        assertContentEquals(limitOnTheWire(10, 200_000), ByteWriter(32).also(limit::writeTo).toByteArray())
        val unbounded = limit.copy(maxBitrate = Bitrate(Long.MAX_VALUE))
        assertContentEquals(limitOnTheWire(10, Int.MAX_VALUE), ByteWriter(32).also(unbounded::writeTo).toByteArray())
    }

    @Test
    fun videoLimit_readFrom_highFrameRateIsTheHighestAndAnImpossibleOneIsRefused() {
        val read = VideoLimit.readFrom(ByteReader(limitOnTheWire(1_000, 200_000)))

        assertEquals(VideoLimit.MAX_FRAME_RATE, read.maxFrameRate)
        assertFailsWith<IllegalArgumentException> { VideoLimit.readFrom(ByteReader(limitOnTheWire(0, 200_000))) }
        assertFailsWith<IllegalArgumentException> { VideoLimit.readFrom(ByteReader(limitOnTheWire(10, 0))) }
    }

    @Test
    fun videoLimit_impossibleValue_isRefused() {
        assertFailsWith<IllegalArgumentException> { VideoLimit(MediaSize(640, MIN_CALL_VIDEO_SIDE - 1)) }
        assertFailsWith<IllegalArgumentException> { VideoLimit(MediaSize(MIN_CALL_VIDEO_SIDE - 1, 360)) }
        assertFailsWith<IllegalArgumentException> { VideoLimit(maxFrameRate = 0) }
        assertFailsWith<IllegalArgumentException> { VideoLimit(maxBitrate = Bitrate(-1)) }
    }

    @Test
    fun systemPayload_callPresence_decode_rejectsTrailingBytes() {
        val original = SystemPayload.CallPresence(
            roomId = RoomId(Uuid.random()),
            state = CallPresenceState.LEFT,
            joinedAgoMillis = 0L,
            flags = CallFlags(),
            watching = emptyList(),
            receiving = VideoLimit.NONE,
            intervalMillis = 15_000,
            sentAt = Instant.fromEpochMilliseconds(1_000L),
        )
        assertFailsWith<IllegalArgumentException> { SystemPayload.CallPresence.decode(original.encode() + byteArrayOf(0)) }
    }

    @Test
    fun systemPayload_decode_dispatchesAllKinds() {
        val ack = SystemPayload.PacketAck(samplePacketId, PacketType.MESSAGE).encode()
        assertTrue(SystemPayload.decode(ack) is SystemPayload.PacketAck)
        val nack = SystemPayload.PacketNack(samplePacketId, PacketType.MESSAGE, PacketNackReason.EXPIRED, null).encode()
        assertTrue(SystemPayload.decode(nack) is SystemPayload.PacketNack)
        val typing = SystemPayload.TypingIndicator(RoomId(Uuid.random()), 1000).encode()
        assertTrue(SystemPayload.decode(typing) is SystemPayload.TypingIndicator)
        val ping = SystemPayload.Ping(samplePacketId, false, 0.5, emptyList()).encode()
        assertTrue(SystemPayload.decode(ping) is SystemPayload.Ping)
        val logOff = SystemPayload.LogOff.encode()
        assertTrue(SystemPayload.decode(logOff) is SystemPayload.LogOff)
        val wake = SystemPayload.PushWake(PeerId("phone")).encode()
        assertTrue(SystemPayload.decode(wake) is SystemPayload.PushWake)
    }

    @Test
    fun systemPayload_pushWake_withAndWithoutSealedPayload_roundTrip() {
        for (original in listOf(
            SystemPayload.PushWake(PeerId("phone")),
            SystemPayload.PushWake(
                PeerId("phone"),
                ByteArray(MAX_PUSH_SEALED_PAYLOAD_BYTES) { 3 },
            ),
        )) {
            val decoded = SystemPayload.decode(original.encode())

            assertEquals(original, decoded)
            assertEquals(SystemEnvelopeKind.PUSH_WAKE, decoded.kind)
            assertContentEquals(original.encode(), decoded.encode())
        }
    }

    @Test
    fun systemPayload_pushWake_emptyOrOverBoundSealedPayload_refused() {
        val overBound = ByteArray(MAX_PUSH_SEALED_PAYLOAD_BYTES + 1)
        val writer = ByteWriter(MAX_PUSH_SEALED_PAYLOAD_BYTES + 32)
        writer.writeByte(SystemEnvelopeKind.PUSH_WAKE.wireValue)
        writer.writePeerId(PeerId("phone"))
        writer.writeNullableByteArray(overBound)

        assertEveryRefused(
            "empty payload" to { SystemPayload.PushWake(PeerId("phone"), ByteArray(0)) },
            "over-bound payload" to { SystemPayload.PushWake(PeerId("phone"), overBound) },
            "over-bound payload on the wire" to { SystemPayload.decode(writer.toByteArray()) },
        )
    }

    @Test
    fun systemPayload_pushWake_decode_rejectsTrailingBytes() {
        val encoded = SystemPayload.PushWake(PeerId("phone")).encode()
        assertFailsWith<IllegalArgumentException> { SystemPayload.decode(encoded + byteArrayOf(0)) }
    }

    @Test
    fun systemPayload_ownDeviceState_roundTrip() {
        for (state in listOf(
            SystemPayload.OwnDeviceState(active = true, declinedCalls = emptySet()),
            SystemPayload.OwnDeviceState(active = false, declinedCalls = List(3) { RoomId(Uuid.random()) }.toSet()),
        )) {
            assertEquals<SystemPayload>(state, SystemPayload.decode(state.encode()))
        }
    }

    @Test
    fun systemPayload_ownDeviceState_decode_rejectsTrailingBytesAndAnUnknownFlag() {
        val encoded = SystemPayload.OwnDeviceState(active = true, declinedCalls = emptySet()).encode()
        assertFailsWith<IllegalArgumentException> { SystemPayload.decode(encoded + byteArrayOf(0)) }
        assertFailsWith<IllegalArgumentException> { SystemPayload.decode(encoded.copyOf().also { it[1] = 2 }) }
    }

    @Test
    fun systemPayload_shownStatus_roundTrip() {
        for (status in ShownStatus.entries) {
            val payload = SystemPayload.ShownStatusState(status)
            assertEquals<SystemPayload>(payload, SystemPayload.decode(payload.encode()))
        }
    }

    @Test
    fun systemPayload_shownStatus_decode_rejectsTrailingBytesAndAnUnknownStatus() {
        val encoded = SystemPayload.ShownStatusState(ShownStatus.AWAY).encode()
        assertFailsWith<IllegalArgumentException> { SystemPayload.decode(encoded + byteArrayOf(0)) }
        assertFailsWith<IllegalArgumentException> { SystemPayload.decode(encoded.copyOf().also { it[1] = 99 }) }
    }

    @Test
    fun systemEnvelopeKind_enum_wireValuesDistinct() {
        val wires = SystemEnvelopeKind.entries.map { it.wireValue }.toSet()
        assertEquals(SystemEnvelopeKind.entries.size, wires.size)
    }

    @Test
    fun systemPayload_packetNack_decode_unknownReasonByte_yieldsNullReason() {
        val encoded = SystemPayload.PacketNack(
            packetId = samplePacketId,
            packetType = PacketType.MESSAGE,
            reason = PacketNackReason.EXPIRED,
            reasonText = null,
        ).encode().copyOf()
        // layout: kind(1) + packetId(16) + packetType(1) + reason(1) + nullableString
        encoded[18] = 127
        val decoded = SystemPayload.PacketNack.decode(encoded)
        assertEquals(samplePacketId, decoded.packetId)
        assertEquals(PacketType.MESSAGE, decoded.packetType)
        assertNull(decoded.reason)
        assertNull(decoded.reasonText)
    }

    @Test
    fun packetNackReason_fromWireValue_coversAll() {
        PacketNackReason.entries.forEach { reason ->
            assertEquals(reason, PacketNackReason.fromWireValue(reason.wireValue))
        }
    }

    private fun assertPacketAckEquals(expected: SystemPayload.PacketAck, actual: SystemPayload.PacketAck) {
        assertEquals(expected.packetId, actual.packetId)
        assertEquals(expected.packetType, actual.packetType)
    }

    private fun assertPacketNackEquals(expected: SystemPayload.PacketNack, actual: SystemPayload.PacketNack) {
        assertEquals(expected.packetId, actual.packetId)
        assertEquals(expected.packetType, actual.packetType)
        assertEquals(expected.reason, actual.reason)
        assertEquals(expected.reasonText, actual.reasonText)
    }

    private fun assertSyncRequestEquals(expected: SyncPayload.Request, actual: SyncPayload.Request) {
        assertEquals(expected.roomId, actual.roomId)
        assertEquals(expected.syncId, actual.syncId)
        assertEquals(expected.missingIds, actual.missingIds)
        assertEquals(expected.knownIds, actual.knownIds)
    }

    private fun assertPingEquals(expected: SystemPayload.Ping, actual: SystemPayload.Ping, case: String) {
        assertEquals(expected.pingId, actual.pingId, case)
        assertEquals(expected.isReply, actual.isReply, case)
        assertEquals(expected.roomFrontiers, actual.roomFrontiers, case)
        // The wire value is quantised to a byte (1/255 granularity).
        assertEquals(
            expected.selfReportedAvailability,
            actual.selfReportedAvailability,
            absoluteTolerance = 1.0 / 255.0,
            message = case,
        )
    }
}
