package org.yapyap.protocol.envelopes

import org.yapyap.protocol.ByteWriter
import org.yapyap.protocol.PeerId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlin.uuid.Uuid

class SignalHeaderCodecTest {

    @Test
    fun signalHeader_everyKindWithBothSessions_encodeDecode_roundTrip() {
        for (kind in WebRtcSignalKind.entries) {
            val original = SignalHeader(kind, WebRtcSessionId.next(), WebRtcSessionId.next())
            assertEquals(original, SignalHeader.decode(original.encode()))
        }
    }

    @Test
    fun signalHeader_firstOfferWithoutTargetSession_encodeDecode_roundTrip() {
        val original = SignalHeader(WebRtcSignalKind.OFFER, WebRtcSessionId.next(), targetSession = null)
        assertEquals(original, SignalHeader.decode(original.encode()))
    }

    @Test
    fun signalHeader_of_carriesTheSignalsKindAndSessions() {
        val signal = WebRtcSignal(
            kind = WebRtcSignalKind.REFUSAL,
            source = PeerId("a".repeat(64)),
            target = PeerId("b".repeat(64)),
            sourceSession = WebRtcSessionId.next(),
            targetSession = WebRtcSessionId.next(),
            payload = ByteArray(0),
        )
        assertEquals(
            SignalHeader(signal.kind, signal.sourceSession, signal.targetSession),
            SignalHeader.of(signal),
        )
    }

    @Test
    fun decode_rejectsTruncatedBuffer() {
        val bytes = SignalHeader(WebRtcSignalKind.ANSWER, WebRtcSessionId.next(), WebRtcSessionId.next()).encode()
        assertFailsWith<IllegalArgumentException> { SignalHeader.decode(bytes.copyOf(bytes.size - 1)) }
    }

    @Test
    fun encode_withoutExtensions_writesNoBlock() {
        val bytes = SignalHeader(WebRtcSignalKind.ICE, WebRtcSessionId.next(), targetSession = null).encode()
        assertEquals(1 + Uuid.SIZE_BYTES + 1, bytes.size)
    }

    @Test
    fun decode_headerWithAnUnknownExtension_readsPastIt() {
        val original = SignalHeader(WebRtcSignalKind.ANSWER, WebRtcSessionId.next(), WebRtcSessionId.next())
        val writer = ByteWriter(64)
        writer.writeBytes(original.encode())
        WireExtensions.write(writer, emptyList(), listOf(WireExtension(7, byteArrayOf(1, 2, 3))))
        assertEquals(original, SignalHeader.decode(writer.toByteArray()))
    }

    @Test
    fun decode_rejectsAnEmptyExtensionBlock() {
        val bytes = SignalHeader(WebRtcSignalKind.ICE, WebRtcSessionId.next(), targetSession = null).encode()
        assertFailsWith<IllegalArgumentException> { SignalHeader.decode(bytes + 0 + 0) }
    }

    @Test
    fun decode_rejectsATruncatedExtensionBlock() {
        val bytes = SignalHeader(WebRtcSignalKind.ICE, WebRtcSessionId.next(), targetSession = null).encode()
        assertFailsWith<IllegalArgumentException> { SignalHeader.decode(bytes + 0) }
    }

    @Test
    fun decode_rejectsUnknownKind() {
        val bytes = SignalHeader(WebRtcSignalKind.OFFER, WebRtcSessionId.next(), targetSession = null).encode()
        bytes[0] = 9
        assertFailsWith<IllegalStateException> { SignalHeader.decode(bytes) }
    }

    @Test
    fun decode_rejectsASessionIdThatIsNotVersion7() {
        val bytes = SignalHeader(WebRtcSignalKind.OFFER, WebRtcSessionId.next(), targetSession = null).encode()
        Uuid.random().toByteArray().copyInto(bytes, destinationOffset = 1)
        assertFailsWith<IllegalArgumentException> { SignalHeader.decode(bytes) }
    }

    @Test
    fun sessionId_ordersByWhenItWasMade() {
        val older = WebRtcSessionId(Uuid.generateV7NonMonotonicAt(Instant.fromEpochMilliseconds(1_700_000_000_000)))
        val newer = WebRtcSessionId(Uuid.generateV7NonMonotonicAt(Instant.fromEpochMilliseconds(1_700_000_000_001)))
        assertTrue(older < newer)
        assertTrue(WebRtcSessionId.next() > newer)
    }
}
