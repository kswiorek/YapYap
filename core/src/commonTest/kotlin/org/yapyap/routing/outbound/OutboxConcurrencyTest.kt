package org.yapyap.routing.outbound


import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.routing.router.KernelHarness
import org.yapyap.routing.router.RouterConfig
import org.yapyap.routing.router.testEnvelope
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.testfixtures.TestStores
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.testfixtures.virtualClock
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * The outbox has no processing round to wait for: a slow send (an offline peer can
 * hold Tor for minutes) must never delay anything queued behind it. Found in practice:
 * a sponsor's intro sat three minutes behind a send to an offline device.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OutboxConcurrencyTest {

    private val local = PeerId("concurrencylocalaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
    private val slowPeer = PeerId("concurrencyslowbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")
    private val fastPeer = PeerId("concurrencyfastcccccccccccccccccccccccccccccccccccccccccccccccccccc")
    private val slowTor = TorEndpoint("slow.onion", 80)
    private val fastTor = TorEndpoint("fast.onion", 80)
    private val now = epochSeconds(10_000)

    private val stores = TestStores()

    @AfterTest
    fun close() = stores.close()

    private inner class Harness(
        val kernel: KernelHarness,
        val slowGate: CompletableDeferred<Unit>,
    ) {
        val tor get() = kernel.tor
        val outbox get() = kernel.outbox
        val processor get() = kernel.processor
        val clock get() = kernel.clock

        suspend fun enqueue(target: PeerId, targetEndpoint: TorEndpoint? = null) =
            processor.enqueueAndWake(envelope(target), clock.now(), targetEndpoint = targetEndpoint)

        fun sendsTo(endpoint: TorEndpoint) = tor.sends.count { it.first == endpoint }
    }

    private suspend fun TestScope.harness(
        routerConfig: RouterConfig = RouterConfig(retryLoopMaxIdlePoll = 60.seconds),
        startLoop: Boolean = true,
    ): Harness {
        val kernel = KernelHarness(
            identity = FakeIdentities(
                localDeviceId = local,
                devices = mapOf(AccountId("concurrency-account") to listOf(slowPeer, fastPeer)),
                torEndpoints = mapOf(slowPeer to slowTor, fastPeer to fastTor),
            ),
            stores = stores,
            clock = virtualClock(now),
            config = routerConfig,
        )
        val slowGate = CompletableDeferred<Unit>()
        kernel.tor.beforeSend = { target, _ -> if (target == slowTor) slowGate.await() }
        for (peer in listOf(slowPeer, fastPeer)) kernel.registry.markReachable(peer, kernel.clock.now())
        if (startLoop) kernel.processor.runIn(backgroundScope)
        runCurrent()
        return Harness(kernel, slowGate)
    }

    private fun envelope(target: PeerId) = testEnvelope(source = local, target = target)

    @Test
    fun slowSend_doesNotDelayEntriesQueuedBehindIt() = runTest {
        val h = harness()
        h.enqueue(slowPeer)
        runCurrent()
        assertEquals(0, h.sendsTo(slowTor), "slow send is still in progress")

        h.enqueue(fastPeer)
        runCurrent()
        assertEquals(1, h.sendsTo(fastTor), "a send queued behind the slow one goes out at once")

        h.slowGate.complete(Unit)
        runCurrent()
        assertEquals(1, h.sendsTo(slowTor))
    }

    @Test
    fun inFlightEntry_isNeverDispatchedTwice_evenOnceDueAgain() = runTest {
        val h = harness()
        var started = 0
        h.tor.beforeSend = { target, _ ->
            if (target == slowTor) {
                started++; h.slowGate.await()
            }
        }
        h.enqueue(slowPeer)
        runCurrent()
        // Long past its retry time while the first send still hangs.
        advanceTimeBy(10.minutes)
        h.processor.wake()
        runCurrent()
        advanceTimeBy(5.seconds)
        runCurrent()
        assertEquals(1, started, "no second send of the same entry while the first is in flight")
    }

    @Test
    fun perTargetCap_holdsBack_andReleasesWhenASlotFrees() = runTest {
        val h = harness(routerConfig = RouterConfig(retryLoopMaxIdlePoll = 60.seconds, outboxMaxInFlightPerTarget = 2))
        var started = 0
        val gate = CompletableDeferred<Unit>()
        h.tor.beforeSend = { target, _ ->
            if (target == slowTor) {
                started++; gate.await()
            }
        }
        repeat(3) { h.enqueue(slowPeer) }
        runCurrent()
        assertEquals(2, started, "only two sends to one peer at a time")

        gate.complete(Unit)
        runCurrent()
        assertEquals(3, started, "the held-back entry goes as soon as a slot frees")
    }

    @Test
    fun globalCap_limitsSendsAcrossPeers() = runTest {
        val h = harness(routerConfig = RouterConfig(retryLoopMaxIdlePoll = 60.seconds, outboxMaxInFlight = 1))
        h.enqueue(slowPeer)
        // Its send takes the slot before the second is queued: the outbox does not send in the order of queuing.
        runCurrent()
        h.enqueue(fastPeer)
        runCurrent()
        assertEquals(0, h.sendsTo(fastTor), "the only slot is taken by the slow send")

        h.slowGate.complete(Unit)
        runCurrent()
        assertEquals(1, h.sendsTo(fastTor))
    }

    @Test
    fun idleLoop_doesNotSpin() = runTest {
        val h = harness()
        advanceTimeBy(10.seconds)
        runCurrent()
        assertTrue(h.outbox.listDueIdsCalls <= 2, "idle outbox polled ${h.outbox.listDueIdsCalls} times in 10 s")
    }

    @Test
    fun peerWithoutLink_waitsForOne_withoutDialingOrCountingAnAttempt() = runTest {
        val h = harness()
        h.slowGate.complete(Unit)
        h.tor.unlinkedEndpoints += slowTor
        h.enqueue(slowPeer)
        h.enqueue(fastPeer)
        runCurrent()

        assertEquals(0, h.sendsTo(slowTor), "no link: the outbox must not dial")
        assertEquals(1, h.sendsTo(fastTor), "a linked peer is unaffected")
        // The parked entry knocks at LinkKeeper.nudge (concrete class:
        // not capturable here — LinkKeeperTest covers nudge-driven opens); the park
        // itself is proven by the no-dial, no-attempt and recheck-delay asserts below.
        val parked = h.outbox.listAllForTarget(slowPeer).single()
        assertEquals(0L, parked.attempts, "a missing link is no attempt at this packet")
        assertEquals(h.clock.now() + RouterConfig().noLinkRecheckDelay, parked.nextRetryAt)
    }

    @Test
    fun parkedEntries_goAsSoonAsTheirLinkComesUp() = runTest {
        val h = harness()
        h.slowGate.complete(Unit)
        h.tor.unlinkedEndpoints += slowTor
        h.enqueue(slowPeer)
        runCurrent()
        assertEquals(0, h.sendsTo(slowTor))

        h.tor.unlinkedEndpoints -= slowTor
        h.processor.onPeerOnline(slowPeer)
        runCurrent()
        assertEquals(1, h.sendsTo(slowTor))
    }

    @Test
    fun bootstrapEntry_withExplicitEndpoint_stillDialsWithoutALink() = runTest {
        val h = harness()
        h.slowGate.complete(Unit)
        h.tor.unlinkedEndpoints += slowTor
        h.enqueue(slowPeer, targetEndpoint = slowTor)
        runCurrent()
        assertEquals(1, h.sendsTo(slowTor), "a newcomer has no link to wait for: one-shot dial")
        assertEquals(listOf<kotlin.time.Duration?>(null), h.tor.sendBudgets, "with the transport's full budget")
    }

    @Test
    fun notRunning_processDueWaitsForItsSends() = runTest {
        val h = harness(startLoop = false)
        h.slowGate.complete(Unit)
        h.outbox.enqueue(envelope(fastPeer), h.clock.now())
        h.processor.processDue()
        assertEquals(1, h.sendsTo(fastTor))
    }
}
