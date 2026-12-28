package org.yapyap.protocol.envelopes

import org.yapyap.protocol.AccountId
import org.yapyap.protocol.DagPayloadType
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.uuid.Uuid

class MessageEnvelopeCodecTest {

    private val source = PeerId("src-device")
    private val target = PeerId("dst-device")

    @Test
    fun messagePayload_text_encodeDecode_roundTrip() {
        val original = DagPayload.Text(
            messageId = MessageId(Uuid.random()),
            roomId = RoomId(Uuid.random()),
            senderAccountId = AccountId("author-account"),
            authorDeviceId = PeerId("author-device"),
            prevIds = listOf(MessageId(Uuid.random())),
            createdAt = epochSeconds(1_700_000_042L),
            text = "hello",
            authorSignature = byteArrayOf(0x01, 0x02, 0x03),
        )
        assertEquals(original, decodeNode<DagPayload.Text>(original.encode()))
    }

    @Test
    fun messageHeader_encodeDecode_roundTrip() {
        // Direct sends write origin == source and finalTarget == target, so direct and
        // relayed packets have one shape; a relay reads the same fields to admit and forward.
        assertRoundTrips(
            MessageHeader::encode,
            MessageHeader::decode,
            "direct" to MessageHeader(origin = source, finalTarget = target),
            "relayed" to MessageHeader(origin = PeerId("other-origin"), finalTarget = target),
        )
    }

    @Test
    fun messageHeader_observableValues_coverOriginAndTarget() {
        val header = MessageHeader(origin = source, finalTarget = target)
        val values = header.observableValues()
        assertEquals(source, values[MessageHeader.Companion.Fields.ORIGIN])
        assertEquals(target, values[MessageHeader.Companion.Fields.FINAL_TARGET])
    }

    @Test
    fun messagePayloadType_enum_wireValuesDistinct() {
        val wires = DagPayloadType.entries.map { it.wireValue }.toSet()
        assertEquals(DagPayloadType.entries.size, wires.size)
    }
}
