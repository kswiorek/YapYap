package org.yapyap.transport.webrtc.backend

import org.yapyap.transport.webrtc.types.WebRtcReachability
import kotlin.test.Test
import kotlin.test.assertEquals

class ReachabilityProbeTest {

    private val host = "candidate:1 1 udp 2122260223 192.168.1.20 50000 typ host generation 0"
    private val hostV6 = "candidate:2 1 udp 2122197247 fd00::20 50001 typ host generation 0"
    private val tcpHost = "candidate:3 1 tcp 1518280447 192.168.1.20 9 typ host tcptype active generation 0"
    private val srflxA =
        "candidate:4 1 udp 1686052607 203.0.113.7 61000 typ srflx raddr 192.168.1.20 rport 50000 generation 0"
    private val srflxB =
        "candidate:5 1 udp 1686052607 203.0.113.7 61042 typ srflx raddr 192.168.1.20 rport 50000 generation 0"
    private val relay =
        "candidate:6 1 udp 41885439 198.51.100.9 3478 typ relay raddr 203.0.113.7 rport 61000 generation 0"

    @Test
    fun classifyCandidates_none_findsNothing() =
        assertEquals(
            WebRtcReachability(host = false, reflexive = false, symmetricNat = false, relay = false),
            classifyCandidates(emptyList()),
        )

    @Test
    fun classifyCandidates_hostOnly_hasNoReflexive() =
        assertEquals(
            WebRtcReachability(host = true, reflexive = false, symmetricNat = false, relay = false),
            classifyCandidates(listOf(host, hostV6, tcpHost)),
        )

    @Test
    fun classifyCandidates_oneMappingPerBase_isNotSymmetric() =
        assertEquals(
            WebRtcReachability(host = true, reflexive = true, symmetricNat = false, relay = false),
            classifyCandidates(listOf(host, srflxA)),
        )

    @Test
    fun classifyCandidates_twoMappingsForOneBase_isSymmetric() =
        assertEquals(
            WebRtcReachability(host = true, reflexive = true, symmetricNat = true, relay = false),
            classifyCandidates(listOf(host, srflxA, srflxB)),
        )

    @Test
    fun classifyCandidates_reflexiveWithoutBase_isNotGroupedAsSymmetric() =
        assertEquals(
            WebRtcReachability(host = true, reflexive = true, symmetricNat = false, relay = false),
            classifyCandidates(
                listOf(
                    host,
                    "candidate:7 1 udp 1686052607 203.0.113.7 61000 typ srflx generation 0",
                    "candidate:8 1 udp 1686052607 203.0.113.7 61042 typ srflx generation 0",
                ),
            ),
        )

    @Test
    fun classifyCandidates_relay_isFound() =
        assertEquals(true, classifyCandidates(listOf(host, relay)).relay)

    @Test
    fun classifyCandidates_sdpAttributeForm_isRead() =
        assertEquals(true, classifyCandidates(listOf("a=$srflxA")).reflexive)

    @Test
    fun classifyCandidates_malformedLines_areIgnored() =
        assertEquals(
            WebRtcReachability(host = false, reflexive = false, symmetricNat = false, relay = false),
            classifyCandidates(
                listOf(
                    "",
                    "candidate:",
                    "garbage typ host",
                    "candidate:1 1 udp 1 1.2.3.4 5 nottyp host"
                )
            ),
        )
}
