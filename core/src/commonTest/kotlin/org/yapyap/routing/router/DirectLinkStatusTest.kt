package org.yapyap.routing.router

import org.yapyap.transport.webrtc.types.WebRtcReachability
import kotlin.test.Test
import kotlin.test.assertEquals

class DirectLinkStatusTest {

    private fun probe(
        host: Boolean = false,
        reflexive: Boolean = false,
        symmetricNat: Boolean = false,
        relay: Boolean = false,
    ) = WebRtcReachability(host = host, reflexive = reflexive, symmetricNat = symmetricNat, relay = relay)

    @Test
    fun directLinkStatus_notProbed_isUnknown() = assertEquals(DirectLinkStatus.UNKNOWN, directLinkStatus(null))

    @Test
    fun directLinkStatus_stableMapping_isDirect() =
        assertEquals(DirectLinkStatus.DIRECT, directLinkStatus(probe(host = true, reflexive = true, relay = true)))

    @Test
    fun directLinkStatus_symmetricNatWithRelay_isRelayedOnly() =
        assertEquals(
            DirectLinkStatus.RELAYED_ONLY,
            directLinkStatus(probe(host = true, reflexive = true, symmetricNat = true, relay = true)),
        )

    @Test
    fun directLinkStatus_symmetricNat_isRestricted() =
        assertEquals(
            DirectLinkStatus.RESTRICTED,
            directLinkStatus(probe(host = true, reflexive = true, symmetricNat = true))
        )

    @Test
    fun directLinkStatus_hostOnly_isRestrictedNotUnavailable() =
        assertEquals(DirectLinkStatus.RESTRICTED, directLinkStatus(probe(host = true)))

    @Test
    fun directLinkStatus_noCandidate_isUnavailable() =
        assertEquals(DirectLinkStatus.UNAVAILABLE, directLinkStatus(probe()))
}
