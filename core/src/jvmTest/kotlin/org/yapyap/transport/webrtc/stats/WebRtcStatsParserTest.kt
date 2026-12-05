package org.yapyap.transport.webrtc.stats

import io.ktor.client.webrtc.WebRtc
import org.yapyap.transport.webrtc.types.WebRtcCandidateType
import org.yapyap.transport.webrtc.types.WebRtcMediaKind
import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

class WebRtcStatsParserTest {

    @Test
    fun parse_recordedSender_readsSelectedPair() {
        val pair = assertNotNull(WebRtcStatsParser.parse(RecordedJvmStats.sender).selectedPair)

        assertEquals(WebRtcCandidateType.HOST, pair.local)
        assertEquals(WebRtcCandidateType.HOST, pair.remote)
        assertEquals(301000L, pair.availableOutgoingBitrate)
        assertEquals(Duration.ZERO, pair.roundTrip)
    }

    @Test
    fun parse_recordedReceiver_readsSelectedPair() {
        val pair = assertNotNull(WebRtcStatsParser.parse(RecordedJvmStats.receiver).selectedPair)

        assertEquals(WebRtcCandidateType.HOST, pair.local)
        assertEquals(WebRtcCandidateType.HOST, pair.remote)
        assertEquals(300000L, pair.availableOutgoingBitrate)
    }

    @Test
    fun parse_recordedSender_readsOneOutboundWithRemoteReport() {
        val stats = WebRtcStatsParser.parse(RecordedJvmStats.sender)

        val outbound = stats.outbound.single()
        assertEquals(WebRtcMediaKind.AUDIO, outbound.kind)
        assertEquals("0", outbound.mid)
        assertEquals(398L, outbound.packetsSent)
        assertEquals(0.0, outbound.remoteFractionLost)
        assertEquals(1.milliseconds, outbound.remoteRoundTrip)
        assertTrue(stats.inbound.isEmpty())
    }

    @Test
    fun parse_recordedSender_readsOneAudioSource() {
        val source = WebRtcStatsParser.parse(RecordedJvmStats.sender).sources.single()

        assertEquals(WebRtcMediaKind.AUDIO, source.kind)
        assertEquals("mic0", source.trackId)
        assertEquals(0.499984740745262, source.audioLevel)
    }

    @Test
    fun parse_recordedReceiver_readsOneInboundAndNothingSent() {
        val stats = WebRtcStatsParser.parse(RecordedJvmStats.receiver)

        val inbound = stats.inbound.single()
        assertEquals(WebRtcMediaKind.AUDIO, inbound.kind)
        assertEquals("mic0", inbound.trackId)
        assertEquals("0", inbound.mid)
        assertEquals(398L, inbound.packetsReceived)
        assertEquals(0L, inbound.packetsLost)
        assertEquals(0.630207220679342, inbound.audioLevel)
        assertTrue(stats.outbound.isEmpty())
        assertTrue(stats.sources.isEmpty())
    }

    @Test
    fun parse_nominatedSucceededPairWithoutTransport_selectsPair() {
        val pair = assertNotNull(
            WebRtcStatsParser.parse(
                listOf(
                    stat(
                        "P1", "candidate-pair",
                        "nominated" to true,
                        "state" to "succeeded",
                        "availableOutgoingBitrate" to 1000.0,
                    ),
                ),
            ).selectedPair,
        )

        assertEquals(1000L, pair.availableOutgoingBitrate)
    }

    @Test
    fun parse_nonNominatedPairOnly_selectsNothing() {
        val stats = listOf(
            stat("P1", "candidate-pair", "nominated" to false, "state" to "succeeded"),
        )

        assertNull(WebRtcStatsParser.parse(stats).selectedPair)
    }

    @Test
    fun parse_selectedFlagPairWithoutTransport_selectsFlaggedPair() {
        val stats = listOf(
            stat("A", "candidate-pair", "selected" to true, "availableOutgoingBitrate" to 1000.0),
            stat("B", "candidate-pair", "availableOutgoingBitrate" to 2000.0),
        )

        assertEquals(1000L, WebRtcStatsParser.parse(stats).selectedPair?.availableOutgoingBitrate)
    }

    @Test
    fun parse_transportNamedPairOverSelectedFlag_selectsNamedPair() {
        val stats = listOf(
            stat("T", "transport", "selectedCandidatePairId" to "B"),
            stat("A", "candidate-pair", "selected" to true, "availableOutgoingBitrate" to 1000.0),
            stat("B", "candidate-pair", "availableOutgoingBitrate" to 2000.0),
        )

        assertEquals(2000L, WebRtcStatsParser.parse(stats).selectedPair?.availableOutgoingBitrate)
    }

    @Test
    fun parse_unknownKindInbound_isSkipped() {
        val stats = listOf(
            stat("I", "inbound-rtp", "kind" to "data", "packetsReceived" to 1L),
        )

        assertTrue(WebRtcStatsParser.parse(stats).inbound.isEmpty())
    }

    @Test
    fun parse_videoInbound_hasNullAudioLevel() {
        val stats = listOf(
            stat("I", "inbound-rtp", "kind" to "video", "audioLevel" to 0.5),
        )

        val inbound = WebRtcStatsParser.parse(stats).inbound.single()
        assertEquals(WebRtcMediaKind.VIDEO, inbound.kind)
        assertNull(inbound.audioLevel)
    }

    @Test
    fun parse_nanRoundTrip_readsNullRoundTrip() {
        assertNull(roundTripOf(Double.NaN))
    }

    @Test
    fun parse_negativeRoundTrip_readsNullRoundTrip() {
        assertNull(roundTripOf(-1.0))
    }

    @Test
    fun parse_audioLevelAboveOne_readsNullAudioLevel() {
        val stats = listOf(
            stat("I", "inbound-rtp", "kind" to "audio", "audioLevel" to 1.5),
        )

        assertNull(WebRtcStatsParser.parse(stats).inbound.single().audioLevel)
    }

    @Test
    fun parse_nanAudioLevel_readsNullAudioLevel() {
        val stats = listOf(
            stat("S", "media-source", "kind" to "audio", "audioLevel" to Double.NaN),
        )

        assertNull(WebRtcStatsParser.parse(stats).sources.single().audioLevel)
    }

    @Test
    fun parse_missingCounters_readZero() {
        val stats = listOf(
            stat("I", "inbound-rtp", "kind" to "audio"),
        )

        val inbound = WebRtcStatsParser.parse(stats).inbound.single()
        assertEquals(0L, inbound.packetsReceived)
        assertEquals(0L, inbound.packetsLost)
    }

    @Test
    fun parse_counterAsIntLongOrBigInteger_readsSameValue() {
        val values = listOf<Any>(42, 42L, BigInteger("42"))

        val received = values.map { value ->
            WebRtcStatsParser.parse(
                listOf(stat("I", "inbound-rtp", "kind" to "audio", "packetsReceived" to value)),
            ).inbound.single().packetsReceived
        }

        assertEquals(listOf(42L, 42L, 42L), received)
    }

    @Test
    fun parse_emptyList_returnsEmptyStats() {
        val stats = WebRtcStatsParser.parse(emptyList())

        assertNull(stats.selectedPair)
        assertTrue(stats.inbound.isEmpty())
        assertTrue(stats.outbound.isEmpty())
        assertTrue(stats.sources.isEmpty())
    }

    private fun roundTripOf(currentRoundTripTime: Double): Duration? {
        val stats = listOf(
            stat("P", "candidate-pair", "selected" to true, "currentRoundTripTime" to currentRoundTripTime),
        )
        return WebRtcStatsParser.parse(stats).selectedPair?.roundTrip
    }

    private fun stat(id: String, type: String, vararg props: Pair<String, Any?>): WebRtc.Stats =
        WebRtc.Stats(id = id, type = type, timestamp = 0L, props = mapOf(*props))
}
