package org.yapyap.routing.candidate

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.PeerId
import org.yapyap.routing.policy.DefaultSyncPeerPolicy
import org.yapyap.routing.policy.SyncPeerPolicy
import org.yapyap.routing.router.KernelHarness
import org.yapyap.routing.router.RouterConfig
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.testfixtures.TestStores
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.transport.session.SessionPhase
import org.yapyap.transport.webrtc.RecordingWebRtcTransport
import org.yapyap.transport.webrtc.types.WebRtcSessionState

/**
 * Shared candidate core with a Call executor: concurrent fetches run bounded beside the
 * due loop, a running row is not processed again, and WAITING expiry hands the next
 * candidate the turn with the first tried last.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CandidateCoreTest {

    private val localDevice = PeerId("candidate-local-device-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
    private val holderDevice = PeerId("candidate-holder-device-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")
    private val holderAccount = AccountId("candidate-holder-account")
    private val now = epochSeconds(10_000L)

    private val stores = TestStores()

    @AfterTest
    fun close() = stores.close()

    /** The app's in-memory ledger, keeping the ids it tracks and how often it was asked for the due ones. */
    private class RecordingLedger(private val real: CandidateLedger<Uuid> = InMemoryCandidateLedger()) :
        CandidateLedger<Uuid> by real {
        private val tracked = mutableSetOf<Uuid>()
        var findDueCalls = 0

        override suspend fun start(id: Uuid, firstAttemptAt: Instant): Boolean =
            real.start(id, firstAttemptAt).also { tracked += id }

        override suspend fun drop(id: Uuid) {
            real.drop(id)
            tracked -= id
        }

        override suspend fun findDue(now: Instant, limit: Int): List<CandidateEntry<Uuid>> =
            real.findDue(now, limit).also { findDueCalls++ }

        operator fun contains(id: Uuid): Boolean = id in tracked

        fun ids(): List<Uuid> = tracked.toList()
    }

    private class FakeStrategy(
        val holders: List<PeerId>,
        override val ledger: RecordingLedger,
        var wanted: Set<Uuid> = emptySet(),
    ) : CandidateStrategy<Uuid> {
        override suspend fun candidateDevices(id: Uuid): List<PeerId> = holders
        override suspend fun idsWithCandidate(device: PeerId): List<Uuid> =
            if (device in holders) ledger.ids() else emptyList()
        override fun retryDelay(id: Uuid, attempts: Int): Duration = RouterConfig().candidateRetryDelayAfter(attempts)
        override suspend fun isWanted(id: Uuid): Boolean = (id in wanted).also { onWantedAsked(id) }

        /** Runs after each answer of [isWanted], before the core acts on it. */
        var onWantedAsked: suspend (Uuid) -> Unit = {}
    }

    private class FixedPeerPolicy(var nextDevice: PeerId? = null) : SyncPeerPolicy {
        override fun pickNextDevice(
            candidates: List<PeerId>,
            declined: Set<PeerId>,
            unanswered: Set<PeerId>,
        ): PeerId? = nextDevice
    }

    private class CoreHarness(
        val scope: TestScope,
        val core: CandidateRequestCore<Uuid>,
        val attempts: RecordingLedger,
        val strategy: FakeStrategy,
        val policy: FixedPeerPolicy,
        val clock: FakeClock,
        val webRtc: RecordingWebRtcTransport,
    ) {
        /** Runs the core's loop, up to where it first waits. */
        fun start() {
            core.runIn(scope.backgroundScope)
            scope.runCurrent()
        }
    }

    private fun TestScope.coreHarness(
        maxConcurrent: Int = 2,
        holderDevices: List<PeerId> = listOf(holderDevice),
        byLinks: Boolean = false,
        run: suspend (id: Uuid, device: PeerId) -> CallOutcome,
    ): CoreHarness {
        val clock = FakeClock(now)
        val webRtc = RecordingWebRtcTransport()
        holderDevices.forEach(webRtc::simulateEnvelopeChannelOpen)
        val kernel = KernelHarness(
            FakeIdentities(localDevice, devices = mapOf(holderAccount to holderDevices)),
            stores,
            webRtc = webRtc,
            clock = clock,
        )
        val attempts = RecordingLedger()
        val strategy = FakeStrategy(holderDevices, attempts)
        val policy = FixedPeerPolicy(nextDevice = holderDevice)
        val core = CandidateRequestCore(
            ctx = kernel.ctx,
            strategy = strategy,
            peerPolicy = if (byLinks) DefaultSyncPeerPolicy(kernel.ctx) else policy,
            executor = AttemptExecutor.Call(MutableStateFlow(maxConcurrent), run),
            maxIdlePoll = MutableStateFlow(50.milliseconds),
            linkKeeper = kernel.torLinkKeeper,
        )
        return CoreHarness(this, core, attempts, strategy, policy, clock, webRtc)
    }

    @Test
    fun concurrentCalls_bothStartBeforeEitherCompletes() = runTest {
        val entered = mutableSetOf<Uuid>()
        val release = CompletableDeferred<Unit>()
        val h = coreHarness { id, _ ->
            entered += id
            release.await()
            CallOutcome.Satisfied
        }
        val first = Uuid.random()
        val second = Uuid.random()
        h.strategy.wanted = setOf(first, second)
        h.core.start(first, now)
        h.core.start(second, now)

        h.start()
        assertEquals(setOf(first, second), entered, "both fetches start before either completes")

        release.complete(Unit)
        runCurrent()
        assertFalse(first in h.attempts)
        assertFalse(second in h.attempts)
    }

    @Test
    fun runningCall_rowIsNotProcessedAgain() = runTest {
        var runs = 0
        val release = CompletableDeferred<Unit>()
        val h = coreHarness { _, _ ->
            runs += 1
            release.await()
            CallOutcome.Satisfied
        }
        val id = Uuid.random()
        h.strategy.wanted = setOf(id)
        h.core.start(id, now)
        h.start()
        assertEquals(1, runs)

        // Force more due passes past the backoff while the call is still running.
        repeat(3) {
            h.clock.advanceBy(61.seconds)
            h.core.wake()
            advanceTimeBy(200.milliseconds)
        }
        assertEquals(1, runs, "a running row is skipped by the due loop")

        release.complete(Unit)
        runCurrent()
        assertFalse(id in h.attempts)
    }

    @Test
    fun unanswered_withLinkedUntriedCandidate_retriesImmediatelyNotAfterBackoff() = runTest {
        val secondDevice = PeerId("candidate-holder-device2-cccccccccccccccccccccccccccc")
        var runs = 0
        val h = coreHarness(holderDevices = listOf(holderDevice, secondDevice)) { _, _ ->
            runs += 1
            if (runs == 1) CallOutcome.Unanswered else CallOutcome.Satisfied
        }
        val id = Uuid.random()
        h.strategy.wanted = setOf(id)
        h.core.start(id, now)

        // The clock stands still, so no backoff ever passes.
        h.start()

        assertEquals(2, runs, "the untried candidate is asked without waiting out the backoff")
        assertFalse(id in h.attempts)
    }

    @Test
    fun linkUp_ofASilentCandidateWhileAnotherIsAsked_hasItAskedNextWithoutBackoff() = runTest {
        val otherDevice = PeerId("candidate-holder-device2-cccccccccccccccccccccccccccc")
        val asked = mutableListOf<PeerId>()
        val releaseOther = CompletableDeferred<Unit>()
        var holderCalls = 0
        val h = coreHarness(holderDevices = listOf(holderDevice, otherDevice), byLinks = true) { _, device ->
            asked += device
            when {
                device == otherDevice -> {
                    releaseOther.await()
                    CallOutcome.NoDirectConnection
                }

                ++holderCalls == 1 -> CallOutcome.Unanswered
                else -> CallOutcome.Satisfied
            }
        }
        val id = Uuid.random()
        h.strategy.wanted = setOf(id)
        h.core.start(id, now)
        h.start()
        assertEquals(listOf(holderDevice, otherDevice), asked)

        h.webRtc.simulateEnvelopeChannelClosed(holderDevice)
        advanceTimeBy(100.milliseconds)
        h.webRtc.simulateEnvelopeChannelOpen(holderDevice)
        h.webRtc.setSessionState(WebRtcSessionState(holderDevice, SessionPhase.CONNECTED))
        advanceTimeBy(200.milliseconds)
        releaseOther.complete(Unit)
        runCurrent()

        assertEquals(listOf(holderDevice, otherDevice, holderDevice), asked)
    }

    @Test
    fun cancel_runningCall_endsIt_andTheIdIsAskedForAnewAtOnce() = runTest {
        var entered = 0
        val h = coreHarness { _, _ ->
            entered++
            awaitCancellation()
        }
        val id = Uuid.random()
        h.strategy.wanted = setOf(id)
        h.core.start(id, now)
        h.start()
        assertEquals(1, entered)

        h.core.cancel(id)
        assertFalse(id in h.attempts)
        assertTrue(h.core.activity.value.isEmpty())
        h.core.askAnew(id)
        runCurrent()

        assertEquals(2, entered)
        assertEquals(mapOf(id to AskingState.ASKED), h.core.activity.value)
    }

    @Test
    fun askAnew_whileTheUnwantedIdIsBeingDropped_keepsIt() = runTest {
        var asked = 0
        val h = coreHarness { _, _ ->
            asked++
            awaitCancellation()
        }
        val id = Uuid.random()
        h.strategy.onWantedAsked = {
            if (h.strategy.wanted.isEmpty()) {
                h.strategy.wanted = setOf(id)
                h.core.askAnew(id)
            }
        }
        h.core.start(id, now)

        h.start()

        assertEquals(1, asked)
        assertTrue(id in h.attempts)
    }

    @Test
    fun activity_endsWhenNobodyIsLeftToAsk() = runTest {
        val h = coreHarness { _, _ -> CallOutcome.Declined }
        val id = Uuid.random()
        h.strategy.wanted = setOf(id)
        h.core.start(id, now)
        assertEquals(mapOf(id to AskingState.DUE), h.core.activity.value)
        h.policy.nextDevice = null

        h.start()

        assertEquals(emptyMap(), h.core.activity.value)
        assertTrue(id in h.attempts, "it rests, it isn't dropped")
    }

    @Test
    fun start_anIdThatRests_isNoActivity() = runTest {
        val h = coreHarness { _, _ -> CallOutcome.Satisfied }
        val id = Uuid.random()
        h.attempts.start(id, now)

        h.core.start(id, now)

        assertTrue(h.core.activity.value.isEmpty())
    }

    @Test
    fun idleLoop_sleepsBetweenPasses() = runTest {
        val h = coreHarness { _, _ -> CallOutcome.Satisfied }
        h.start()

        advanceTimeBy(500.milliseconds)
        runCurrent()

        // maxIdlePoll is 50 ms: a pass at the start and one for each. A loop that re-wakes itself runs thousands.
        assertTrue(h.attempts.findDueCalls <= 11, "idle loop ran ${h.attempts.findDueCalls} passes")
    }
}
