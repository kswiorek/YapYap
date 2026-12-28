package org.yapyap.routing.policy

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.PeerId
import org.yapyap.routing.presence.FakePeerAvailabilityStore
import org.yapyap.routing.presence.PeerAvailabilityRegistry
import org.yapyap.routing.router.RouterConfig
import org.yapyap.routing.router.testRoutingContext
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.testfixtures.epochSeconds

class RelaySelectionPolicyTest {

    private fun peer(suffix: String) = PeerId("relay-$suffix")

    @Test
    fun selectRelaysByScores_takesSinglePeerWhenBudgetMet() {
        val selected = selectRelaysByScores(
            scored = listOf(peer("a") to 0.9, peer("b") to 0.8),
            targetProbability = 0.85,
            maxRelays = 3,
            minScore = 0.0,
        )
        assertEquals(listOf(peer("a")), selected)
    }

    @Test
    fun selectRelaysByScores_takesMoreUntilProbabilityMet() {
        val selected = selectRelaysByScores(
            scored = listOf(peer("a") to 0.6, peer("b") to 0.6),
            targetProbability = 0.95,
            maxRelays = 3,
            minScore = 0.0,
        )
        // 1 - (0.4 * 0.4) = 0.84 < 0.95: both needed; no more candidates.
        assertEquals(listOf(peer("a"), peer("b")), selected)
    }

    @Test
    fun selectRelaysByScores_respectsMaxRelays() {
        val selected = selectRelaysByScores(
            scored = listOf(peer("a") to 0.5, peer("b") to 0.5, peer("c") to 0.5),
            targetProbability = 0.99,
            maxRelays = 2,
            minScore = 0.0,
        )
        assertEquals(listOf(peer("a"), peer("b")), selected)
    }

    @Test
    fun selectRelaysByScores_skipsPeersBelowMinScore() {
        val selected = selectRelaysByScores(
            scored = listOf(peer("a") to 0.6, peer("b") to 0.05),
            targetProbability = 0.9,
            maxRelays = 3,
            minScore = 0.1,
        )
        assertEquals(listOf(peer("a")), selected)
    }

    @Test
    fun selectRelaysByScores_zeroScorePeerContributesNothing() {
        val selected = selectRelaysByScores(
            scored = listOf(peer("a") to 0.4, peer("b") to 0.4, peer("optedOut") to 0.0),
            targetProbability = 0.9,
            maxRelays = 3,
            minScore = 0.0,
        )
        assertEquals(listOf(peer("a"), peer("b")), selected)
    }

    @Test
    fun selectRelaysByScores_zeroTargetProbabilityReturnsEmpty() {
        val selected = selectRelaysByScores(
            scored = listOf(peer("a") to 0.9),
            targetProbability = 0.0,
            maxRelays = 3,
            minScore = 0.0,
        )
        assertTrue(selected.isEmpty())
    }

    @Test
    fun selectRelays_selectsBestPeersExcludingSelfAndTarget() = runTest {
        val self = peer("self")
        val target = peer("target")
        val sibling = peer("sibling")
        val other = peer("other")

        val ctx = testRoutingContext(
            FakeIdentities(
                self,
                devices = mapOf(
                    AccountId("acct-self") to listOf(self),
                    AccountId("acct-t") to listOf(target, sibling),
                    AccountId("acct-o") to listOf(other),
                ),
            ),
        )

        val registry = PeerAvailabilityRegistry(
            clock = FakeClock(epochSeconds(1_000L)),
            routerConfig = MutableStateFlow(RouterConfig()),
            store = FakePeerAvailabilityStore(),
        )
        // Self and target score best: only their exclusion keeps them out.
        seedEffectiveScores(registry, mapOf(self to 0.99, target to 0.95, sibling to 0.8, other to 0.6))

        val policy = DefaultRelaySelectionPolicy(ctx, registry, MutableStateFlow(RouterConfig()))
        val relays = policy.selectRelays(target)

        assertTrue(relays.isNotEmpty())
        assertFalse(relays.contains(self), "self must not be used as a relay")
        assertFalse(relays.contains(target), "target device must not be used as a relay to itself")
        // The target's sibling device is a legitimate relay and should be preferred.
        assertEquals(sibling, relays.first())
    }

    @Test
    fun selectRelays_skipsPeersWithoutAnyScore() = runTest {
        val self = peer("self")
        val target = peer("target")
        val known = peer("known")
        val unknown = peer("unknown")

        val ctx = testRoutingContext(
            FakeIdentities(
                self,
                devices = mapOf(
                    AccountId("acct-t") to listOf(target),
                    AccountId("acct-k") to listOf(known, unknown),
                ),
            ),
        )

        val registry = PeerAvailabilityRegistry(
            clock = FakeClock(epochSeconds(1_000L)),
            routerConfig = MutableStateFlow(RouterConfig()),
            store = FakePeerAvailabilityStore(),
        )
        seedEffectiveScores(registry, mapOf(known to 0.6)) // "unknown" has no score

        val policy = DefaultRelaySelectionPolicy(ctx, registry, MutableStateFlow(RouterConfig()))
        val relays = policy.selectRelays(target)

        assertTrue(relays.contains(known))
        assertFalse(relays.contains(unknown))
    }

    /** Boosts measured scores with one sweep, then sets reported so effective == [scores]. */
    private suspend fun seedEffectiveScores(registry: PeerAvailabilityRegistry, scores: Map<PeerId, Double>) {
        val t0 = epochSeconds(1_000L)
        scores.keys.forEach { registry.markReachable(it, t0) }
        registry.sweep()
        scores.forEach { (peer, effective) ->
            val measured = registry.reliabilityScore(peer)!!
            registry.noteSelfReported(peer, effective * effective / measured)
        }
    }
}