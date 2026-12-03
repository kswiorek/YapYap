package org.yapyap.routing.router

import org.yapyap.transport.webrtc.types.WebRtcReachability
import kotlin.test.Test
import kotlin.test.assertEquals

class DirectReachTest {

    private fun probe(
        host: Boolean = false,
        reflexive: Boolean = false,
        symmetricNat: Boolean = false,
        relay: Boolean = false,
    ) = WebRtcReachability(host = host, reflexive = reflexive, symmetricNat = symmetricNat, relay = relay)

    @Test
    fun directReach_notProbed_isUnknown() = assertEquals(DirectReach.UNKNOWN, directReach(null))

    @Test
    fun directReach_stableMapping_isDirect() =
        assertEquals(DirectReach.DIRECT, directReach(probe(host = true, reflexive = true, relay = true)))

    @Test
    fun directReach_symmetricNatWithRelay_isRelayedOnly() =
        assertEquals(
            DirectReach.RELAYED_ONLY,
            directReach(probe(host = true, reflexive = true, symmetricNat = true, relay = true)),
        )

    @Test
    fun directReach_symmetricNat_isRestricted() =
        assertEquals(
            DirectReach.DIRECT_RESTRICTED,
            directReach(probe(host = true, reflexive = true, symmetricNat = true))
        )

    @Test
    fun directReach_hostOnly_isRestrictedNotUnavailable() =
        assertEquals(DirectReach.DIRECT_RESTRICTED, directReach(probe(host = true)))

    @Test
    fun directReach_noCandidate_isUnavailable() = assertEquals(DirectReach.UNAVAILABLE, directReach(probe()))
}
