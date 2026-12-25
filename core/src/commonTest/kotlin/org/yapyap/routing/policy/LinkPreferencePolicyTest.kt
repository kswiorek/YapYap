package org.yapyap.routing.policy

import kotlinx.coroutines.flow.MutableStateFlow
import org.yapyap.protocol.PeerId
import org.yapyap.routing.router.RouterConfig
import org.yapyap.routing.router.RouterTransport
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class LinkPreferencePolicyTest {

    private val peer = PeerId("a".repeat(64))
    private val policy = LinkPreferencePolicy(
        MutableStateFlow(RouterConfig(linkPreference = listOf(RouterTransport.WEBRTC, RouterTransport.TOR))),
    )
    private val both = setOf(RouterTransport.TOR, RouterTransport.WEBRTC)

    private fun transport(links: Set<RouterTransport>, retries: Long) = policy.resolve(peer, links, retries).transport

    @Test
    fun firstSend_bothLinksOpen_takesThePreferredOne() {
        assertEquals(RouterTransport.WEBRTC, transport(both, retries = 0))
    }

    @Test
    fun retry_bothLinksOpen_takesTurns() {
        assertEquals(RouterTransport.TOR, transport(both, retries = 1), "the first may only look open")
        assertEquals(RouterTransport.WEBRTC, transport(both, retries = 2))
        assertEquals(RouterTransport.TOR, transport(both, retries = 3))
    }

    @Test
    fun retry_oneLinkOpen_takesIt() {
        assertEquals(RouterTransport.WEBRTC, transport(setOf(RouterTransport.WEBRTC), retries = 1))
        assertEquals(RouterTransport.TOR, transport(setOf(RouterTransport.TOR), retries = 2))
    }

    @Test
    fun noLinkOpen_hasNoTransport() {
        assertNull(transport(emptySet(), retries = 1))
    }
}
