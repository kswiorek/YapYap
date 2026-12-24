package org.yapyap.protocol.envelopes

import org.yapyap.protocol.MAX_WIRE_ID_LIST
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.MessagePayloadFamily
import org.yapyap.protocol.RoomId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.uuid.Uuid

class ReadStatePayloadCodecTest {
    private fun room(tips: Int = 1, baselineKnown: Boolean = false) =
        ReadStatePayload.RoomTips(RoomId(Uuid.random()), List(tips) { MessageId(Uuid.random()) }, baselineKnown)

    @Test
    fun readState_roundTripsThroughMessagePayload() {
        val state = ReadStatePayload(listOf(room(), room(tips = 3), room(tips = 0, baselineKnown = true)))

        val decoded = assertIs<ReadStatePayload>(MessagePayload.decode(state.encode()))

        assertEquals(state, decoded)
        assertEquals(MessagePayloadFamily.READ_STATE, decoded.family)
    }

    @Test
    fun readState_unknownExtensions_arePreserved() {
        val state = ReadStatePayload(listOf(room()), listOf(WireExtension(9, byteArrayOf(1, 2))))

        assertEquals(state.unknownExtensions, ReadStatePayload.decode(state.encode()).unknownExtensions)
    }

    @Test
    fun readState_emptyOrOverBounds_isRefused() {
        assertFailsWith<IllegalArgumentException> { ReadStatePayload(emptyList()) }
        assertFailsWith<IllegalArgumentException> { ReadStatePayload(List(ReadStatePayload.MAX_ROOMS + 1) { room() }) }
        assertFailsWith<IllegalArgumentException> { room(tips = 0) }
        assertFailsWith<IllegalArgumentException> { room(tips = MAX_WIRE_ID_LIST + 1) }
    }
}
